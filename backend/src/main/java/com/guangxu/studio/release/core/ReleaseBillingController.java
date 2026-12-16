package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
@RequestMapping("/api/v1/billing")
class ReleaseBillingController {
    private final ReleaseBilling billing;
    private final ReleaseIdentity identity;
    private final byte[] sandboxSecret;

    ReleaseBillingController(ReleaseBilling billing, ReleaseIdentity identity,
            @Value("${STUDIO_BILLING_SANDBOX_SECRET:}") String sandboxSecret) {
        this.billing = billing;
        this.identity = identity;
        this.sandboxSecret = sandboxSecret.isBlank() ? new byte[0] : Base64.getDecoder().decode(sandboxSecret);
        if (this.sandboxSecret.length > 0 && this.sandboxSecret.length < 32) {
            throw new IllegalArgumentException("STUDIO_BILLING_SANDBOX_SECRET needs at least 32 bytes");
        }
    }

    record CreateOrder(UUID requestKey, String kind, int amountYuan, boolean enterpriseSelected, boolean oldBalanceConsent) {}
    record Callback(UUID orderId, int amountFen, String paymentRef) {}

    @GetMapping
    Map<String, Object> overview(HttpServletRequest request) {
        return billing.overview(identity.requireUser(request));
    }

    @PostMapping("/orders")
    ReleaseBilling.Order create(HttpServletRequest request, @RequestBody CreateOrder input) {
        return billing.create(identity.requireUser(request), input.requestKey(), input.kind(), input.amountYuan(),
            input.enterpriseSelected(), input.oldBalanceConsent());
    }

    @PostMapping("/orders/{order}/cancel")
    ReleaseBilling.Order cancel(HttpServletRequest request, @PathVariable UUID order) {
        return billing.cancel(identity.requireUser(request), order);
    }

    @PostMapping("/orders/{order}/sandbox-pay")
    ReleaseBilling.Order pay(HttpServletRequest request, @PathVariable UUID order) {
        return billing.sandboxPay(identity.requireUser(request), order);
    }

    @PostMapping("/orders/{order}/refund")
    List<ReleaseBilling.Refund> refund(HttpServletRequest request, @PathVariable UUID order) {
        return billing.requestRefund(identity.requireUser(request), order);
    }

    @PostMapping("/orders/{order}/sandbox-refund")
    List<ReleaseBilling.Refund> confirmRefund(HttpServletRequest request, @PathVariable UUID order) {
        return billing.sandboxRefund(identity.requireUser(request), order);
    }

    @PostMapping("/sandbox/callback")
    ReleaseBilling.Order sandboxCallback(@RequestBody Callback input,
            @RequestHeader(value = "X-Studio-Sandbox-Signature", required = false) String signature) {
        if (!billing.sandboxEnabled() || sandboxSecret.length == 0 || !validSignature(input, signature)) {
            throw new ApiException(403, "PAYMENT_SIGNATURE_INVALID", "沙箱支付签名未通过");
        }
        return billing.sandboxCallback(input.orderId(), input.amountFen(), input.paymentRef());
    }

    private boolean validSignature(Callback input, String signature) {
        if (signature == null || signature.length() != 64 || input.orderId() == null || input.paymentRef() == null) return false;
        try {
            String message = input.orderId() + "\n" + input.amountFen() + "\n" + input.paymentRef();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sandboxSecret, "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)),
                HexFormat.of().parseHex(signature));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }
}

