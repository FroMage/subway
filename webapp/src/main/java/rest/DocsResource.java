package rest;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import jakarta.ws.rs.Path;

public class DocsResource extends Controller {

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance setup();
        public static native TemplateInstance validation();
    }

    @Path("/docs/setup")
    public TemplateInstance setup() {
        return Templates.setup();
    }

    @Path("/docs/validation")
    public TemplateInstance validation() {
        return Templates.validation();
    }
}
