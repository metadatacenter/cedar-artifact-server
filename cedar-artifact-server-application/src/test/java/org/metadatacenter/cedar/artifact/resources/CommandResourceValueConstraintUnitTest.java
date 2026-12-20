package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.ValidationFinding;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ErrorItem;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.model.validation.report.WarningItem;

import java.util.List;
import java.util.Set;

/**
 * Pure unit tests for {@link CommandResource}'s canonical JSON value-constraint parsing and validation,
 * exercising the real {@link org.metadatacenter.model.validation.CedarValidator} and
 * {@link org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader} without persistence or network I/O.
 */
public class CommandResourceValueConstraintUnitTest {

  // ----------------------------------------------------------------------------------------- body parsing

  @Test
  public void emptyOrBlankBodyIsRefusedAs400() {
    for (String body : new String[]{null, "", "   \n\t  "}) {
      CedarBadRequestException ex = Assertions.assertThrows(CedarBadRequestException.class,
          () -> CommandResource.parseValueConstraintBody(body));
      Assertions.assertEquals(CedarErrorKey.INVALID_INPUT, ex.getErrorPack().getErrorKey());
      Assertions.assertEquals("emptyBody", ex.getErrorPack().getErrorReasonKey().getValue());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{not json",
      "[]",
      "\"just a string\"",
      "42",
      "null",
      "{} trailing",
      "{\"schema:name\":\"a\",\"schema:name\":\"b\"}"
  })
  public void malformedDuplicateKeyOrNonObjectJsonIsRefusedWithoutLeaks(String body) {
    CedarBadRequestException ex = Assertions.assertThrows(CedarBadRequestException.class,
        () -> CommandResource.parseValueConstraintBody(body));
    Assertions.assertEquals(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY, ex.getErrorPack().getErrorKey());
    Assertions.assertEquals("malformedJson", ex.getErrorPack().getErrorReasonKey().getValue());
    Assertions.assertEquals("The request body is not a single JSON object", ex.getErrorPack().getMessage());
  }

  // --------------------------------------------------------------------------------------- valid definitions

  @ParameterizedTest
  @ValueSource(strings = {"text.json", "numeric.json", "branch.json"})
  public void publishedCanonicalFixturesValidateCleanlyWithoutMutatingInput(String fixture) throws Exception {
    ObjectNode document = ValueConstraintValidationFixtures.definitionJson(fixture);
    ObjectNode snapshotBefore = document.deepCopy();

    ValidationReport report = CommandResource.validateValueConstraintDocument(document);

    Assertions.assertEquals(CedarValidationReport.IS_VALID, report.getValidationStatus());
    Assertions.assertTrue(report.canSave());
    Assertions.assertTrue(report.isValid());
    Assertions.assertTrue(report.getErrors().isEmpty());
    Assertions.assertTrue(report.getWarnings().isEmpty());
    Assertions.assertTrue(report.getFindings().isEmpty());
    Assertions.assertEquals(snapshotBefore, document, "validation must not mutate the input document");
  }

  @Test
  public void draftFloatingAndMixedCodedDefinitionsValidateCleanly() throws Exception {
    for (ObjectNode doc : List.of(
        ValueConstraintValidationFixtures.draftTextDefinitionJson(),
        ValueConstraintValidationFixtures.floatingBranchDraftJson(),
        ValueConstraintValidationFixtures.codedMixedOperandsDefinitionJson())) {
      ValidationReport report = CommandResource.validateValueConstraintDocument(doc);
      Assertions.assertTrue(report.canSave(), "expected valid report: " + report);
      Assertions.assertTrue(report.isValid(), "expected fully valid report: " + report);
      Assertions.assertEquals(CedarValidationReport.IS_VALID, report.getValidationStatus());
    }
  }

  // ------------------------------------------------------------------------------------- structural refusals

  @ParameterizedTest
  @ValueSource(strings = {
      CedarResourceType.AtType.FIELD,
      CedarResourceType.AtType.STATIC_FIELD,
      CedarResourceType.AtType.ELEMENT,
      CedarResourceType.AtType.TEMPLATE,
      "https://example.org/ValueDomain"
  })
  public void wrongAtTypeIsRejectedStructurally(String wrongType) throws Exception {
    ObjectNode doc = ValueConstraintValidationFixtures.definitionJson("text.json");
    doc.put(LinkedData.TYPE, wrongType);

    ValidationReport report = CommandResource.validateValueConstraintDocument(doc);
    assertStructuralFailure(report);
  }

  @Test
  public void wrongIdPrefixAndWrongSchemaVersionAreRejectedStructurally() throws Exception {
    ObjectNode wrongId = ValueConstraintValidationFixtures.definitionJson("text.json");
    wrongId.put(LinkedData.ID, "https://repo.metadatacenter.org/template-fields/10000000-0000-4000-8000-000000000001");
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(wrongId));

    ObjectNode wrongVersion = ValueConstraintValidationFixtures.definitionJson("text.json");
    wrongVersion.put("schema:schemaVersion", "1.6.0");
    ValidationReport versionReport = CommandResource.validateValueConstraintDocument(wrongVersion);
    assertStructuralFailure(versionReport);
    Assertions.assertTrue(versionReport.getFindings().stream().anyMatch(f -> "schemaVersion".equals(f.code())));
  }

  @Test
  public void fieldLocalAndRuleDefectsAreRejectedStructurally() throws Exception {
    // Field-local key on standalone definition
    ObjectNode withUi = ValueConstraintValidationFixtures.draftTextDefinitionJson();
    withUi.putObject("_ui").put("inputType", "textfield");
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(withUi));

    ObjectNode withRequiredValue = ValueConstraintValidationFixtures.draftTextDefinitionJson();
    ((ObjectNode) withRequiredValue.get("_valueConstraints")).put("requiredValue", true);
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(withRequiredValue));

    // Inverted string bounds and bad regex
    ObjectNode invertedString = ValueConstraintValidationFixtures.draftTextDefinitionJson();
    ((ObjectNode) invertedString.get("_valueConstraints")).put("minLength", 20).put("maxLength", 5);
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(invertedString));

    ObjectNode badRegex = ValueConstraintValidationFixtures.draftTextDefinitionJson();
    ((ObjectNode) badRegex.get("_valueConstraints")).put("regex", "[unclosed");
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(badRegex));

    // Numeric: inverted bounds and decimalPlaces on integral datatype
    ObjectNode invertedNumeric = ValueConstraintValidationFixtures.definitionJson("numeric.json");
    ((ObjectNode) invertedNumeric.get("_valueConstraints")).put("minValue", 200).put("maxValue", 10);
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(invertedNumeric));

    ObjectNode intWithDecimals = ValueConstraintValidationFixtures.definitionJson("numeric.json");
    ((ObjectNode) intWithDecimals.get("_valueConstraints")).put("datatype", "xsd:int").put("decimalPlaces", 2);
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(intWithDecimals));

    // Coded: empty values, an intersection of fewer than two operands, and a rule that refers to its own revision
    ObjectNode emptyCoded = ValueConstraintValidationFixtures.definitionJson("branch.json");
    ((ObjectNode) emptyCoded.get("_valueConstraints")).putArray("values");
    assertStructuralFailure(CommandResource.validateValueConstraintDocument(emptyCoded));

    ObjectNode compositeIntersection = ValueConstraintValidationFixtures.definitionJson("branch.json");
    ArrayNode compositeValues = ((ObjectNode) compositeIntersection.get("_valueConstraints")).putArray("values");
    ObjectNode intersection = compositeValues.addObject();
    intersection.put("type", "intersection");
    intersection.putArray("of");
    ValidationReport intersectionReport = CommandResource.validateValueConstraintDocument(compositeIntersection);
    assertStructuralFailure(intersectionReport);
    Assertions.assertTrue(intersectionReport.getFindings().stream()
        .anyMatch(f -> "/_valueConstraints/values/0".equals(f.path())), intersectionReport.toString());

    ObjectNode withExclude = ValueConstraintValidationFixtures.definitionJson("branch.json");
    ((ObjectNode) withExclude.get("_valueConstraints")).putArray("exclude").addObject()
        .put("type", "reference")
        .put("id", ValueConstraintValidationFixtures.BRANCH_ID)
        .put("version", "1.0.0");
    ValidationReport excludeReport = CommandResource.validateValueConstraintDocument(withExclude);
    assertStructuralFailure(excludeReport);
    Assertions.assertTrue(excludeReport.getFindings().stream()
        .anyMatch(f -> "dependency-cycle".equals(f.code())), excludeReport.toString());
  }

  // ------------------------------------------------------------------------- model reader & renderer verdict

  @Test
  public void readerRejectionAddsAStructuralFindingToAnOtherwiseValidReport() throws Exception {
    ObjectNode doc = ValueConstraintValidationFixtures.definitionJson("text.json");
    // Exercise the reader fallback independently of the schema, which already rejects @nest.
    ValidationReport valid = CommandResource.validateValueConstraintDocument(doc);
    Assertions.assertTrue(valid.canSave());
    doc.putObject("@nest");

    ValidationReport report = CommandResource.withValueConstraintModelVerdict(valid, doc,
        CommandResource.VALUE_CONSTRAINT_RENDERINGS);
    assertStructuralFailure(report);
    Assertions.assertTrue(report.getFindings().stream()
            .anyMatch(f -> "unknown-key".equals(f.code()) && "/@nest".equals(f.path())),
        "expected reader diagnostic unknown-key at /@nest, got: " + report.getFindings());
  }

  @Test
  public void nullOrThrowingRendererBlocksValidationStructurally() throws Exception {
    ObjectNode doc = ValueConstraintValidationFixtures.definitionJson("text.json");

    ValidationReport nullRenderReport = CommandResource.validateValueConstraintDocument(doc,
        List.of(new CommandResource.ValueConstraintRendering("JSON", model -> null)));
    assertStructuralFailure(nullRenderReport);
    Assertions.assertTrue(nullRenderReport.getErrors().stream()
        .anyMatch(e -> e.getMessage().contains("renderer returned null")));

    ValidationReport throwingRenderReport = CommandResource.validateValueConstraintDocument(doc,
        List.of(new CommandResource.ValueConstraintRendering("YAML", model -> {
          throw new IllegalStateException("yaml broken");
        })));
    assertStructuralFailure(throwingRenderReport);
    Assertions.assertTrue(throwingRenderReport.getErrors().stream()
        .anyMatch(e -> e.getMessage().contains("yaml broken")));

    ValidationReport blankMessageRenderReport = CommandResource.validateValueConstraintDocument(doc,
        List.of(new CommandResource.ValueConstraintRendering("YAML", model -> {
          throw new IllegalStateException();
        })));
    assertStructuralFailure(blankMessageRenderReport);
    Assertions.assertTrue(blankMessageRenderReport.getErrors().stream()
        .anyMatch(e -> e.getMessage().contains("rendering failed")));
  }

  @Test
  public void nonCedarReportAdapterPreservesWarningsAndAddsStructuralFinding() throws Exception {
    ObjectNode doc = ValueConstraintValidationFixtures.definitionJson("text.json");
    WarningItem existingWarning = new WarningItem("preexisting warning", "/");
    ValidationReport customReport = new ValidationReport() {
      @Override public String getValidationStatus() { return CedarValidationReport.IS_VALID; }
      @Override public Set<WarningItem> getWarnings() { return Set.of(existingWarning); }
      @Override public Set<ErrorItem> getErrors() { return Set.of(); }
    };

    ValidationReport combined = CommandResource.withValueConstraintModelVerdict(customReport, doc,
        List.of(new CommandResource.ValueConstraintRendering("JSON", model -> null)));
    assertStructuralFailure(combined);
    Assertions.assertTrue(combined.getWarnings().contains(existingWarning));
  }

  private static void assertStructuralFailure(ValidationReport report) {
    Assertions.assertEquals(CedarValidationReport.IS_INVALID, report.getValidationStatus());
    Assertions.assertFalse(report.canSave());
    Assertions.assertFalse(report.isValid());
    Assertions.assertFalse(report.getErrors().isEmpty());
    Assertions.assertTrue(report.getFindings().stream()
            .anyMatch(f -> f.category() == ValidationFinding.Category.STRUCTURAL),
        "expected at least one structural finding: " + report.getFindings());
  }

  @Test
  void retiredValueSetOperandIsRejectedInStandaloneDefinitions() throws Exception {
    ObjectNode doc = ValueConstraintValidationFixtures.codedMixedOperandsDefinitionJson();
    ArrayNode values = (ArrayNode) doc.at("/_valueConstraints/values");
    ObjectNode valueSet = values.addObject();
    valueSet.put("type", "valueSet");
    valueSet.put("sourceAcronym", "CADSR-VS");
    valueSet.put("termBaseIri", "https://data.bioontology.org/ontologies/CADSR-VS/classes/example");
    valueSet.put("termBaseLabel", "Example Value Set");

    ValidationReport report = CommandResource.validateValueConstraintDocument(doc);
    assertStructuralFailure(report);
    Assertions.assertTrue(report.getFindings().stream().anyMatch(f -> "unsupportedOperator".equals(f.code())));
  }
}
