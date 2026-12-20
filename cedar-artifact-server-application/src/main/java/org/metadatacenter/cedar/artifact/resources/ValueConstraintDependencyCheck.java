package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintException;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.util.mongo.MongoUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.Optional;

/**
 * Checks the references of a coded value constraint against the store before the constraint is written.
 *
 * <p>A coded rule can reference another value constraint in its values, in an intersection or in its exclusion.
 * Each reference identifies one exact published revision. The check reads every revision the rule depends on,
 * directly or through the rules of another, and refuses the write unless each is the published coded revision its
 * reference identifies. A chain of references that returns to a revision already in it, the constraint being
 * written included, is refused. So is a resolution deeper or wider than {@link ValueConstraintProjection.Limits#DEFAULT}.
 * The artifact library's resolution performs these checks, so a definition is stored only if the same resolution
 * can later project it into a bound field.
 *
 * <p>The store is trusted. The resource server decides whether the caller may use each revision before the write
 * reaches this server.
 */
final class ValueConstraintDependencyCheck {

  private static final String RULES = "/" + ModelNodeNames.VALUE_CONSTRAINTS;

  /** The revision stored under an identifier, whatever its status, or null. */
  @FunctionalInterface
  interface Store {
    @Nullable JsonNode find(String id) throws IOException;
  }

  private ValueConstraintDependencyCheck() {
  }

  /**
   * Refuses a definition whose references do not resolve. A definition without a reference passes unread.
   *
   * @throws ValueConstraintException when a referenced revision is missing, is not the published coded revision
   *                                  its reference identifies, or leads back to a revision already in the chain,
   *                                  or the resolution exceeds its limits; the path locates the operand in the
   *                                  definition's document
   * @throws IOException              when the store can not be read
   */
  static void verify(ValueConstraintArtifact definition, Store store) throws IOException {
    if (!(definition.rules() instanceof ValueConstraintRules.CodedRules coded)
        || coded.references().findAny().isEmpty()) {
      return;
    }
    // The model refuses a rule that names its own revision, so a cycle can only close through a stored revision.
    URI self = definition.jsonLdId().orElse(null);
    try {
      ValueConstraintProjection.resolveRules(coded, id -> lookup(store, id, self),
          ValueConstraintProjection.Limits.DEFAULT);
    } catch (UncheckedIOException e) {
      throw e.getCause();
    } catch (ValueConstraintException e) {
      if (e.path().startsWith(RULES + "/") || e.path().equals(RULES)) {
        throw e;
      }
      throw new ValueConstraintException(e.failure(), e.detail(), RULES + e.path());
    }
  }

  /**
   * The reason a refusal carries. A cycle is an invalid rule, since the reason vocabulary has no code of its own
   * for it; the response states the library's code beside it.
   */
  static CedarErrorReasonKey reason(ValueConstraintFailure failure) {
    return reason(failure.code());
  }

  /** The reason for a library failure code, or the generic validation reason when there is none. */
  static CedarErrorReasonKey reason(@Nullable String code) {
    return ValueConstraintFailure.DEPENDENCY_CYCLE.code().equals(code) ? CedarErrorReasonKey.INVALID_RULE
        : CedarErrorReasonKey.fromCode(code);
  }

  /**
   * The stored revision with this identifier. One that can not be read as a value constraint is unavailable, and
   * a chain that reaches the constraint being written is a cycle.
   */
  private static Optional<ValueConstraintArtifact> lookup(Store store, URI id, @Nullable URI self) {
    if (id.equals(self)) {
      throw new ValueConstraintException(ValueConstraintFailure.DEPENDENCY_CYCLE,
          "a value constraint it references refers, through others, back to it", RULES);
    }
    JsonNode stored;
    try {
      stored = store.find(id.toString());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (!(stored instanceof ObjectNode object)) {
      return Optional.empty();
    }
    ObjectNode document = object.deepCopy();
    MongoUtils.removeIdField(document);
    try {
      return Optional.of(new JsonValueConstraintReader().readValueConstraintArtifact(document));
    } catch (RuntimeException unreadable) {
      return Optional.empty();
    }
  }
}
