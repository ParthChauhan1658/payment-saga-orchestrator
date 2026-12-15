package com.paymentsaga.orchestrator;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/v1/orders")
public class OrderController {

    private static final int MAX_KEY_LENGTH = 255; // orders.idempotency_key
    private static final int MAX_STEPS = 10;
    private static final Pattern CURRENCY = Pattern.compile("[A-Za-z]{3}");

    private final OrderService orders;
    private final RequestHasher hasher;
    private final ObjectMapper objectMapper;

    public OrderController(OrderService orders, RequestHasher hasher, ObjectMapper objectMapper) {
        this.orders = orders;
        this.hasher = hasher;
        this.objectMapper = objectMapper;
    }

    /**
     * 201 when captured; 200 when a step failed and the order was fully compensated. The body is taken as bytes
     * because the request hash is computed over exactly what was sent.
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<OrderResponse> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) byte[] body) {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidRequestException("Idempotency-Key header of 1-255 characters is required");
        }
        CreateOrderRequest request = parse(body);
        if (request.totalAmount() == null || request.totalAmount() <= 0) {
            throw new InvalidRequestException("total_amount must be a positive integer");
        }
        if (request.currency() == null || !CURRENCY.matcher(request.currency()).matches()) {
            throw new InvalidRequestException("currency must be a three-letter code");
        }
        List<StepSpec> steps = steps(request);
        long sum = 0;
        for (StepSpec step : steps) {
            sum = Math.addExact(sum, step.amount()); // bounded: at most MAX_STEPS steps of positive longs; see steps()
        }
        if (sum != request.totalAmount()) {
            throw new InvalidRequestException("step amounts must add up to total_amount");
        }

        SagaResult result = orders.place(key, hasher.hash(body), request.totalAmount(),
                request.currency().toLowerCase(Locale.ROOT), steps);
        return ResponseEntity.status(result.captured() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(OrderResponse.of(result));
    }

    private CreateOrderRequest parse(byte[] body) {
        if (body == null) {
            throw new InvalidRequestException("request body is required");
        }
        try {
            CreateOrderRequest request = objectMapper.readValue(body, CreateOrderRequest.class);
            if (request == null) {
                throw new InvalidRequestException("request body must be a JSON object");
            }
            return request;
        } catch (IOException e) {
            throw new InvalidRequestException("request body is not a valid order");
        }
    }

    private static List<StepSpec> steps(CreateOrderRequest request) {
        if (request.steps() == null || request.steps().isEmpty() || request.steps().size() > MAX_STEPS) {
            throw new InvalidRequestException("steps must hold between 1 and " + MAX_STEPS + " entries");
        }
        List<StepSpec> steps = new ArrayList<>();
        long sum = 0;
        for (CreateOrderRequest.Step step : request.steps()) {
            if (step == null || step.amount() == null || step.amount() <= 0) {
                throw new InvalidRequestException("every step needs a positive integer amount");
            }
            if (step.accountId() == null || step.accountId().isBlank() || step.accountId().length() > 255) {
                throw new InvalidRequestException("every step needs an account_id");
            }
            // Checked as it grows so that the later sum cannot overflow.
            if (step.amount() > Long.MAX_VALUE - sum) {
                throw new InvalidRequestException("step amounts are too large");
            }
            sum += step.amount();
            steps.add(new StepSpec(PaymentMethod.parse(step.paymentMethod()), step.accountId(), step.amount()));
        }
        return steps;
    }
}
