package rest;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;
import model.User;

@Authenticated
public class ProtectedResource extends ControllerWithUser<User> {

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance protectedPage(User user);
    }

    public TemplateInstance protectedPage() {
        return Templates.protectedPage(getUser());
    }
}
