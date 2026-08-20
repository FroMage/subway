package rest;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;

public class DocsResource extends Controller {

    @Context
    UriInfo uriInfo;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance setup();
        public static native TemplateInstance validation();
        public static native TemplateInstance usage(String repoBaseUrl);
    }

    @Path("/docs/setup")
    public TemplateInstance setup() {
        return Templates.setup();
    }

    @Path("/docs/validation")
    public TemplateInstance validation() {
        return Templates.validation();
    }

    @Path("/docs/usage")
    public TemplateInstance usage() {
        String repoBaseUrl = uriInfo.getBaseUri().resolve("repo").toString();
        return Templates.usage(repoBaseUrl);
    }
}
