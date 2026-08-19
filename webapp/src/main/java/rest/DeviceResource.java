package rest;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.UUID;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import model.DeviceCode;
import util.PATAuthService;

@Path("/api/device")
public class DeviceResource {

    private static final int EXPIRES_SECONDS = 900;
    private static final int POLL_INTERVAL = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    @Inject
    PATAuthService authService;

    @Context
    UriInfo uriInfo;

    public record CodeRequest(String tokenName) {
    }

    public record CodeResponse(String deviceCode, String userCode,
            String verificationUri, String verificationUriComplete,
            int expiresIn, int interval) {
    }

    public record TokenRequest(String deviceCode) {
    }

    public record TokenResponse(String accessToken, String tokenName) {
    }

    public record ErrorResponse(String error) {
    }

    @POST
    @Path("/code")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Transactional
    public CodeResponse requestCode(CodeRequest request) {
        String tokenName = request.tokenName() != null ? request.tokenName() : "MVN";

        DeviceCode dc = new DeviceCode();
        dc.deviceCode = UUID.randomUUID().toString();
        dc.userCode = generateUserCode();
        dc.tokenName = tokenName;
        dc.createdAt = LocalDateTime.now();
        dc.expiresAt = dc.createdAt.plusSeconds(EXPIRES_SECONDS);
        dc.persist();

        String baseUri = uriInfo.getBaseUri().toString();
        if (baseUri.endsWith("/")) {
            baseUri = baseUri.substring(0, baseUri.length() - 1);
        }
        String verificationUri = baseUri + "/device";
        String verificationUriComplete = verificationUri + "?code=" + dc.userCode;

        return new CodeResponse(dc.deviceCode, dc.userCode,
                verificationUri, verificationUriComplete,
                EXPIRES_SECONDS, POLL_INTERVAL);
    }

    @POST
    @Path("/token")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Transactional
    public Response pollToken(TokenRequest request) {
        if (request.deviceCode() == null) {
            return Response.status(400)
                    .entity(new ErrorResponse("invalid_request"))
                    .build();
        }

        DeviceCode dc = DeviceCode.findByDeviceCode(request.deviceCode());
        if (dc == null) {
            return Response.status(400)
                    .entity(new ErrorResponse("invalid_grant"))
                    .build();
        }

        if (dc.expiresAt.isBefore(LocalDateTime.now())) {
            return Response.status(400)
                    .entity(new ErrorResponse("expired_token"))
                    .build();
        }

        if (dc.consumed) {
            return Response.status(400)
                    .entity(new ErrorResponse("invalid_grant"))
                    .build();
        }

        if (dc.approvedBy == null) {
            return Response.status(400)
                    .entity(new ErrorResponse("authorization_pending"))
                    .build();
        }

        dc.consumed = true;
        return Response.ok(new TokenResponse(dc.generatedToken, dc.tokenName)).build();
    }

    private static String generateUserCode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            sb.append((char) ('A' + RANDOM.nextInt(26)));
        }
        sb.append('-');
        for (int i = 0; i < 4; i++) {
            sb.append(RANDOM.nextInt(10));
        }
        return sb.toString();
    }
}
