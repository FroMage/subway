package rest;

import io.quarkiverse.renarde.util.RedirectException;
import io.quarkus.qute.TemplateException;

import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

import jakarta.ws.rs.core.Response;

public class TemplateExceptionMapper {

    @ServerExceptionMapper
    public Response handleTemplateException(TemplateException e) {
        if (e.getCause() instanceof RedirectException re) {
            return re.response;
        }
        throw e;
    }
}
