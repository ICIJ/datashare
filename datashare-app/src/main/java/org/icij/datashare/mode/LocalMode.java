package org.icij.datashare.mode;

import net.codestory.http.routes.Routes;
import org.icij.datashare.policies.TaskPolicyChecker;
import org.icij.datashare.session.CsrfFilter;
import org.icij.datashare.session.LocalUserFilter;
import org.icij.datashare.session.McpProjectScopeFilter;
import org.icij.datashare.web.*;
import java.util.Map;
import java.util.Properties;

public class LocalMode extends CommonMode {
    LocalMode(Properties properties) {
        super(properties);
    }

    LocalMode(Map<String, Object> properties) {
        super(properties);
    }

    @Override
    protected void configure() {
        super.configure();
        bind(IndexWaiterFilter.class).asEagerSingleton();
        bind(StatusResource.class).asEagerSingleton();
        bind(CsrfFilter.class).asEagerSingleton();
        bind(LocalUserFilter.class).asEagerSingleton();
        bind(TaskPolicyChecker.class).toInstance(TaskPolicyChecker.ALLOW_ALL);
        bindMcpTools();
        configurePersistence();
    }

    @Override
    protected Routes addModeConfiguration(Routes routes) {
        return routes.add(TaskResource.class).add(TreeResource.class).add(IndexResource.class).add(UserResource.class)
                     .add(NamedEntityResource.class).add(DocumentResource.class).add(ArtifactResource.class)
                     .add(DocumentUserRecommendationResource.class).add(BatchSearchResource.class)
                     .add(PluginResource.class).add(ExtensionResource.class).add(ProjectResource.class)
                     .add(FtmResource.class).add(PathBannerResource.class).add(ExtractionMappingResource.class)
                     .add(EntityExportResource.class).add(NerResource.class).add(ContentTypeResource.class)
                     .add(McpResource.class).add(ModelResource.class).filter(IndexWaiterFilter.class)
                     .filter(LocalUserFilter.class).filter(McpProjectScopeFilter.class).filter(CsrfFilter.class);
    }
}
