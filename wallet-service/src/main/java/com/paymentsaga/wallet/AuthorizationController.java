package com.paymentsaga.wallet;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class AuthorizationController {

    private static final int MAX_KEY_LENGTH = 255; // authorizations.idempotency_key

    private final AuthorizationService authorizations;

    public AuthorizationController(AuthorizationService authorizations) {
        this.authorizations = authorizations;
    }

    /** A declined authorization (insufficient balance) is an outcome, not an error: 200 with status FAILED. */
    @PostMapping(value = "/authorize", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AuthorizeResponse authorize(@RequestBody(required = false) AuthorizeRequest request) {
        if (request == null) {
            throw new InvalidRequestException("request body is required");
        }
        String key = key(request.idempotencyKey());
        UUID accountId = PublicId.ACCOUNT.parse(request.accountId());
        if (request.amount() == null || request.amount() <= 0) {
            throw new InvalidRequestException("amount must be a positive integer");
        }
        Authorization authorization = authorizations.authorize(key, accountId, request.amount());
        return new AuthorizeResponse(PublicId.AUTHORIZATION.format(authorization.id()), authorization.status());
    }

    @PostMapping(value = "/capture", consumes = MediaType.APPLICATION_JSON_VALUE)
    public StatusResponse capture(@RequestBody(required = false) OperationRequest request) {
        if (request == null) {
            throw new InvalidRequestException("request body is required");
        }
        return new StatusResponse(authorizations.capture(
                key(request.idempotencyKey()), PublicId.AUTHORIZATION.parse(request.authorizationId())));
    }

    @PostMapping(value = "/void", consumes = MediaType.APPLICATION_JSON_VALUE)
    public StatusResponse voidAuthorization(@RequestBody(required = false) OperationRequest request) {
        if (request == null) {
            throw new InvalidRequestException("request body is required");
        }
        return new StatusResponse(authorizations.voidAuthorization(
                key(request.idempotencyKey()), PublicId.AUTHORIZATION.parse(request.authorizationId())));
    }

    /**
     * Finds the authorization an authorize call with this key created. It lets a caller whose reply was
     * lost learn what happened, and void a hold it never got the id of.
     */
    @GetMapping("/authorizations/by-key/{idempotencyKey}")
    public AuthorizeResponse byKey(@PathVariable String idempotencyKey) {
        Authorization authorization = authorizations.findByKey(key(idempotencyKey))
                .orElseThrow(AuthorizationNotFoundException::new);
        return new AuthorizeResponse(PublicId.AUTHORIZATION.format(authorization.id()), authorization.status());
    }

    private static String key(String key) {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidRequestException("idempotency_key of 1-255 characters is required");
        }
        return key;
    }
}
