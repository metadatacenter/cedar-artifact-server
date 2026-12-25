package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.model.validation.FieldValuePolicy;
import org.metadatacenter.model.validation.ValidationFinding;
import org.metadatacenter.model.validation.ValidationPolicy;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Request-scoped exact-identifier checks. Each request may take 5 seconds, and all checks of a write
 * share 10 seconds and at most 256 distinct requests. A request that fails or runs out of time marks
 * its service unresponsive for the rest of the write, so every later check of that service is
 * unavailable without a request. A save therefore waits at most 5 seconds for a service that does
 * not answer, such as the terminology service while BioPortal hangs, whose own lookup budget is 20
 * seconds. The shared limit stays below the time the resource server waits for this server,
 * {@code servers.artifact.timeouts} in {@code cedar-main.yml}. Above it, the resource server could
 * report a failed save that this server goes on to store. Unavailability never becomes a negative
 * membership answer. Requests are not retried.
 *
 * <p>A save tolerates an unavailable check, so nothing downstream reports one. The write's
 * unavailable values are logged as one line, counted by service and reason, rather than one line
 * each: a service that is down fails every value of every write, and a large instance holds
 * hundreds. The validation report returned to the caller still names each value.
 */
final class SemanticValueVerification {
  @FunctionalInterface interface Sender { HttpResponse<String> send(HttpRequest request) throws Exception; }
  private static final Logger log = LoggerFactory.getLogger(SemanticValueVerification.class);
  private static final Duration CALL_LIMIT = Duration.ofSeconds(5);
  static final Duration WRITE_LIMIT = Duration.ofSeconds(10);
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private static final Map<String, String> AUTHORITY_ROUTES = Map.of(
      "ext-orcid", "orcid", "ext-ror", "ror", "ext-rrid", "rrid", "ext-pubmed", "pmid",
      "ext-doi", "doi", "ext-pfas", "comp-tox", "ext-nih-grant-id", "nih-grant");
  // A base is absent where its service is not configured, and the authorization where the request carried none.
  private final @Nullable String terminologyBase, bridgeBase, authorization;
  private final Sender sender;
  private final Map<String, JsonNode> checked = new HashMap<>();
  private final Set<String> unresponsive = new HashSet<>();
  private final Map<String, Integer> unavailableValues = new LinkedHashMap<>();
  private final LongSupplier nanoTime;
  private final long deadline;

  SemanticValueVerification(@Nullable String terminologyBase, @Nullable String bridgeBase, @Nullable String authorization) {
    this(terminologyBase, bridgeBase, authorization, request -> HTTP.send(request, HttpResponse.BodyHandlers.ofString()));
  }
  SemanticValueVerification(@Nullable String terminologyBase, @Nullable String bridgeBase, @Nullable String authorization,
                            Sender sender) {
    this(terminologyBase, bridgeBase, authorization, sender, System::nanoTime);
  }
  SemanticValueVerification(@Nullable String terminologyBase, @Nullable String bridgeBase, @Nullable String authorization,
                            Sender sender, LongSupplier nanoTime) {
    this.terminologyBase = terminologyBase;
    this.bridgeBase = bridgeBase;
    this.authorization = authorization;
    this.sender = sender;
    this.nanoTime = nanoTime;
    this.deadline = nanoTime.getAsLong() + WRITE_LIMIT.toNanos();
  }

  void defaults(JsonNode schema, String path, CedarValidationReport report) {
    if (schema == null || !schema.isObject()) return;
    if (schema.path("items").isObject()) { defaults(schema.get("items"), path + "/items", report); return; }
    JsonNode value = schema.path("_valueConstraints").path("defaultValue");
    if (value.isObject() && value.path("termUri").isTextual())
      verify(schema, value.get("termUri").textValue(), path + "/_valueConstraints/defaultValue/termUri", report);
    else if (value.isTextual() && !value.textValue().isEmpty())
      verify(schema, value.textValue(), path + "/_valueConstraints/defaultValue", report);
    schema.path("properties").fields().forEachRemaining(child -> {
      if (isChild(child.getValue())) defaults(child.getValue(), path + "/properties/" + escape(child.getKey()), report);
    });
  }

  void instance(JsonNode instance, JsonNode schema, String path, CedarValidationReport report) {
    if (instance == null || schema == null || !schema.isObject()) return;
    if (schema.path("items").isObject()) {
      if (instance.isArray()) for (int i = 0; i < instance.size(); i++)
        instance(instance.get(i), schema.get("items"), path + "/" + i, report);
      return;
    }
    if (!instance.isObject()) return;
    JsonNode iri = instance.path("@id");
    if (iri.isTextual() && !iri.textValue().isEmpty()) verify(schema, iri.textValue(), path + "/@id", report);
    schema.path("properties").fields().forEachRemaining(child -> {
      if (isChild(child.getValue())) instance(instance.get(child.getKey()), child.getValue(), path + "/" + escape(child.getKey()), report);
    });
  }

  private void verify(JsonNode field, String iri, String path, CedarValidationReport report) {
    boolean controlled = FieldValuePolicy.isControlled(field);
    ObjectNode body = JsonMapper.MAPPER.createObjectNode().put(controlled ? "termIri" : "iri", iri);
    String endpoint;
    if (controlled) {
      endpoint = endpoint(terminologyBase, "bioportal/validate-term");
      body.set("valueConstraints", field.path("_valueConstraints"));
    } else {
      String input = field.path("_ui").path("inputType").asText();
      String authority = AUTHORITY_ROUTES.get(input);
      if (authority == null) return;
      endpoint = endpoint(bridgeBase, "ext-auth/" + authority + "/verify");
    }
    String key = endpoint + "\n" + body;
    JsonNode result = checked.get(key);
    if (result == null) {
      result = request(endpoint, body, controlled);
      checked.put(key, result);
    }
    ValidationFinding.VerificationStatus status = switch (result.path("status").asText()) {
      case "passed" -> ValidationFinding.VerificationStatus.PASSED;
      case "failed" -> ValidationFinding.VerificationStatus.FAILED;
      case "notChecked" -> ValidationFinding.VerificationStatus.NOT_CHECKED;
      default -> ValidationFinding.VerificationStatus.UNAVAILABLE;
    };
    if (status == ValidationFinding.VerificationStatus.UNAVAILABLE)
      unavailableValues.merge(result.path("reason").asText(result.path("message").asText("no reason given")), 1, Integer::sum);
    String code = result.path("code").asText("semanticUnavailable");
    report.resolveVerification(new ValidationFinding(code, ValidationPolicy.category(code), path,
        result.path("message").asText("Semantic verification is unavailable."), status));
  }

  private JsonNode request(@Nullable String endpoint, JsonNode body, boolean controlled) {
    if (endpoint == null) return unavailable("the verifying service", "no address is configured for it");
    if (checked.size() >= 256) return unavailable(endpoint, "the write reached its limit of 256 distinct checks");
    long remaining = deadline - nanoTime.getAsLong();
    if (remaining <= 0)
      return unavailable(endpoint, "the write used its " + WRITE_LIMIT.toSeconds() + " seconds of checking");
    if (unresponsive.contains(endpoint)) return unavailable(endpoint, "an earlier check of this write found it unresponsive");
    try {
      HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint))
          .timeout(Duration.ofNanos(Math.min(CALL_LIMIT.toNanos(), remaining)))
          .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
      if (authorization != null) request.header("Authorization", authorization);
      var response = sender.send(request.build());
      if (response.statusCode() != 200) {
        unresponsive.add(endpoint);
        return unavailable(endpoint, "it answered " + response.statusCode());
      }
      JsonNode answer = JsonMapper.MAPPER.readTree(response.body());
      if (!answer.path("code").isTextual() || !answer.path("message").isTextual()
          || !ValidationPolicy.acceptsSemanticResult(controlled, answer.path("status").asText(), answer.path("code").asText())
          || !body.path(controlled ? "termIri" : "iri").equals(answer.path("iri")))
        return unavailable(endpoint, "its answer was not a verdict on the identifier it was asked about");
      return answer;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      unresponsive.add(endpoint);
      return unavailable(endpoint, "the request was interrupted");
    } catch (Exception failure) {
      unresponsive.add(endpoint);
      return unavailable(endpoint, failure.toString());
    }
  }
  /**
   * One line describing the values of this write that went without verification, counted by
   * service and reason, or nothing when every value was verified.
   */
  Optional<String> unavailableSummary() {
    int total = unavailableValues.values().stream().mapToInt(Integer::intValue).sum();
    if (total == 0) return Optional.empty();
    return Optional.of("Semantic verification was unavailable for " + total + (total == 1 ? " value" : " values")
        + " of this write: " + unavailableValues.entrySet().stream()
            .map(e -> e.getValue() + " because " + e.getKey()).collect(Collectors.joining("; ")));
  }
  /**
   * Logs {@link #unavailableSummary()} after one validation's checks, then starts the count again. A
   * write that validates twice shares one instance, so each validation logs only its own values.
   */
  void logUnavailable() {
    unavailableSummary().ifPresent(log::warn);
    unavailableValues.clear();
  }
  private static JsonNode unavailable(String endpoint, String reason) {
    return JsonMapper.MAPPER.createObjectNode().put("status", "unavailable").put("code", "semanticUnavailable")
        .put("message", "Semantic verification is unavailable.").put("reason", endpoint + " " + reason);
  }
  private static @Nullable String endpoint(@Nullable String base, String path) {
    return base == null || base.isEmpty() ? null : base + (base.endsWith("/") ? "" : "/") + path;
  }
  private static boolean isChild(JsonNode field) { return field.path("_ui").isObject() || field.path("items").path("_ui").isObject(); }
  private static String escape(String key) { return key.replace("~", "~0").replace("/", "~1"); }
}
