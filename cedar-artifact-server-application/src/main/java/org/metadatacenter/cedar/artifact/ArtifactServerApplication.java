package org.metadatacenter.cedar.artifact;

import com.mongodb.client.MongoClient;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.*;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceApplicationWithMongo;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.model.ServerName;

public class ArtifactServerApplication extends CedarMicroserviceApplicationWithMongo<ArtifactServerConfiguration> {


  public static void main(String[] args) throws Exception {
    new ArtifactServerApplication().run(args);
  }

  @Override
  protected ServerName getServerName() {
    return ServerName.ARTIFACT;
  }

  @Override
  protected void initializeWithBootstrap(Bootstrap<ArtifactServerConfiguration> bootstrap, CedarConfig cedarConfig) {
  }

  @Override
  public void initializeApp() {
    MongoConfig artifactServerConfig = cedarConfig.getArtifactServerConfig();
    CedarDataServices.initializeMongoClientFactoryForDocuments(artifactServerConfig.getMongoConnection());

    MongoClient mongoClientForDocuments = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();

    initMongoServices(mongoClientForDocuments, artifactServerConfig);
  }

  @Override
  public void runApp(ArtifactServerConfiguration configuration, Environment environment) {

    environment.jersey().register(new org.metadatacenter.cedar.util.dw.ArtifactReadFormatFilter());
    environment.jersey().register(new ArtifactServiceAuthenticationFilter(cedarConfig.getArtifactService()));

    final CedarMicroserviceIndexResource index =
        new CedarMicroserviceIndexResource(cedarConfig, getServerName());
    environment.jersey().register(index);
    environment.jersey().register(new ArtifactCountsResource(cedarConfig, templateFieldService, templateElementService, templateService, templateInstanceService, valueConstraintService));

    final TemplateFieldsResource fields = new TemplateFieldsResource(cedarConfig, templateFieldService);
    fields.setBindingSources(valueConstraintService);
    environment.jersey().register(fields);

    final TemplateElementsResource elements = new TemplateElementsResource(cedarConfig, templateElementService);
    elements.setBindingSources(valueConstraintService);
    environment.jersey().register(elements);

    final TemplatesResource templates = new TemplatesResource(cedarConfig, templateService, templateInstanceService);
    templates.setBindingSources(valueConstraintService);
    environment.jersey().register(templates);

    final TemplateInstancesResource instances = new TemplateInstancesResource(cedarConfig, templateInstanceService,
        templateService);
    environment.jersey().register(instances);

    // The reference guard and schema writers share the same MongoDB collections.
    final ValueConstraintsResource valueConstraints = new ValueConstraintsResource(cedarConfig, valueConstraintService,
        valueConstraintReferenceGuard);
    environment.jersey().register(valueConstraints);

    final CommandResource commands = new CommandResource(cedarConfig, templateService);
    environment.jersey().register(commands);

  }
}
