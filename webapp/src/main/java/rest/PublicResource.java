package rest;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

public class PublicResource extends Controller {

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance index();
    }

    public TemplateInstance index() {
        return Templates.index();
    }
}
