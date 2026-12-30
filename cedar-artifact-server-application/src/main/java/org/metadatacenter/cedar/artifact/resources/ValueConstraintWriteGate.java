package org.metadatacenter.cedar.artifact.resources;

import org.metadatacenter.util.http.ValueConstraintQuery;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.ValueConstraintFeaturesConfig;

import java.util.List;

/**
 * Decides whether this server may write a standalone value constraint.
 *
 * <p>A draft can be created or replaced when the deployment has enabled definition writes and this server can judge
 * a definition before storing it. The switch is on by default. The server reads every definition with the
 * artifact library's value-constraint reader, renders it and validates it against the value-constraint meta-schema,
 * so model support is available.
 *
 * <p>The lifecycle changes through internal transitions, and through nothing else. Publication replaces a draft
 * with its published revision, and a successor creates a new draft that follows a published revision, at a minted
 * identity by POST or at the unused identity of the path by PUT. Only the
 * public resource server requests a transition. It names the transition in the {@value #TRANSITION_PARAMETER} query
 * parameter, on a request that the service filter has authenticated with the internal service key. A transition is a
 * write, so it is also refused while definition writes are disabled.
 *
 * <p>Deletion uses the definition write switch and an authoritative reference check.
 * Only a successor transition can set a predecessor link.
 */
final class ValueConstraintWriteGate {

  /** The internal query parameter that names a lifecycle transition. A caller's request never carries it here. */
  static final String TRANSITION_PARAMETER = ValueConstraintQuery.TRANSITION;

  /** Why a write is refused. The code is the stable machine-readable reason a refusal carries. */
  enum Refusal {
    DEFINITION_WRITES_DISABLED("definitionWritesDisabled",
        "Writes of value constraints are disabled in this deployment."),
    MODEL_SUPPORT_UNAVAILABLE("modelSupportUnavailable",
        "This server can not yet read or validate a value constraint, so it stores none."),
    REFERENCE_CHECK_UNAVAILABLE("referenceCheckUnavailable",
        "A value constraint can not be deleted until an authoritative check that nothing references it is available."),
    LIFECYCLE_UNAVAILABLE("lifecycleUnavailable",
        "The lifecycle of a value constraint changes only through the publication and successor transitions."),
    UNEXPECTED_TRANSITION("unexpectedTransition",
        "The request names a lifecycle transition this method does not perform. Publication is a PUT and a "
            + "successor is a POST or a PUT at an unused identity, each named exactly once."),
    TRUSTED_SERVICE_REQUIRED("trustedServiceRequired",
        "A lifecycle transition is accepted only from an authenticated internal service.");

    private final String code;
    private final String message;

    Refusal(String code, String message) {
      this.code = code;
      this.message = message;
    }

    String code() {
      return code;
    }

    String message() {
      return message;
    }
  }

  /** A lifecycle transition, identified by the value of {@value #TRANSITION_PARAMETER}. */
  enum Transition {
    /** Replaces a draft with its published revision. Requested with PUT on the draft, conditionally. */
    PUBLISH("publish", "PUT"),
    /** Changes a draft's pav:version without changing its status or content. Requested with PUT, conditionally. */
    RENUMBER("renumber", "PUT"),
    /**
     * Creates a draft that follows a published revision, at a minted identity when requested with POST, or at the
     * unused identity of the path when requested with PUT.
     */
    SUCCESSOR("successor", "POST"),
    /** A new series, minted by POST or created at a checked, unused identity by PUT. */
    COPY("copy", "POST");

    private final String value;
    private final String method;

    Transition(String value, String method) {
      this.value = value;
      this.method = method;
    }

    String value() {
      return value;
    }

    String method() {
      return method;
    }
  }

  /**
   * What a write request asks for: an ordinary draft write when both members are null, a transition, or a refusal.
   */
  record TransitionRequest(@Nullable Transition transition, @Nullable Refusal refusal) {

    static final TransitionRequest ORDINARY = new TransitionRequest(null, null);

    boolean ordinary() {
      return transition == null && refusal == null;
    }
  }

  /**
   * Whether this server reads and validates value constraints before storing them: the artifact library's reader
   * and renderers and the validation library's value-constraint meta-schema are wired into the write path.
   */
  static final boolean MODEL_SUPPORT_AVAILABLE = true;

  private ValueConstraintWriteGate() {
  }

  /** The refusal of a draft create or replacement, or null when the write may proceed. */
  static @Nullable Refusal refusal(@Nullable ValueConstraintFeaturesConfig features) {
    return refusal(features != null && features.isDefinitionWrites(), MODEL_SUPPORT_AVAILABLE);
  }

  static @Nullable Refusal refusal(boolean definitionWritesEnabled, boolean modelSupportAvailable) {
    if (!definitionWritesEnabled) {
      return Refusal.DEFINITION_WRITES_DISABLED;
    }
    if (!modelSupportAvailable) {
      return Refusal.MODEL_SUPPORT_UNAVAILABLE;
    }
    return null;
  }

  /**
   * What a write asks for. {@code values} are every value of {@value #TRANSITION_PARAMETER} the request carries.
   * No value is an ordinary write. A transition needs exactly one value, the method that performs it and a request
   * the internal service filter has verified. Any other combination, including an empty or repeated value, is
   * refused rather than read as an ordinary write.
   */
  static TransitionRequest transition(String method, @Nullable List<String> values, boolean verifiedInternalService) {
    if (values == null || values.isEmpty()) {
      return TransitionRequest.ORDINARY;
    }
    if (values.size() != 1) {
      return new TransitionRequest(null, Refusal.UNEXPECTED_TRANSITION);
    }
    Transition requested = null;
    for (Transition candidate : Transition.values()) {
      // A copy and a successor also create at an identity the resource server chose, by PUT.
      if (candidate.value().equals(values.get(0)) && (candidate.method().equals(method)
          || (candidate == Transition.COPY || candidate == Transition.SUCCESSOR) && "PUT".equals(method))) {
        requested = candidate;
      }
    }
    if (requested == null) {
      return new TransitionRequest(null, Refusal.UNEXPECTED_TRANSITION);
    }
    if (!verifiedInternalService) {
      return new TransitionRequest(null, Refusal.TRUSTED_SERVICE_REQUIRED);
    }
    return new TransitionRequest(requested, null);
  }

  /** The refusal of a direct change of predecessor links, which no switch lifts. */
  static Refusal lifecycleRefusal() {
    return Refusal.LIFECYCLE_UNAVAILABLE;
  }
}
