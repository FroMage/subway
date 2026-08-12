package rest;

import jakarta.ws.rs.Path;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

@Path("/login")
public class LoginResource extends Controller {

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance login();
    }

    public TemplateInstance login() {
        return Templates.login();
    }
}
