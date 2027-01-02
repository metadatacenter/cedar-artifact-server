# cedar-artifact-server

[![CI](https://github.com/metadatacenter/cedar-artifact-server/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/metadatacenter/cedar-artifact-server/actions/workflows/ci.yml)

The internal persistence service for CEDAR templates, template elements, template fields, and metadata
instances. It stores artifact JSON in MongoDB; authorization and workspace graph operations belong to
the resource server at the public edge.

The deployable Dropwizard service is in `cedar-artifact-server-application`.

## Development

Requires Java 21. Infrastructure versions and startup order are managed for the whole local CEDAR
stack, so do not install a repository-specific MongoDB version from this README.

From a configured CEDAR workspace, build and run the stack with `cedarcli` (`cedarcli build java`,
`cedarcli native start all`), or run this repository's tests directly with `./mvnw verify`.

Setup, build, test, dependency, and runtime instructions are maintained in the
[CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md).

## Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.
