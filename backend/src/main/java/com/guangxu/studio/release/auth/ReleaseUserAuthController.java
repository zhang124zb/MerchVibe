package com.guangxu.studio.release.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Profile("release & user-api")
class ReleaseUserAuthController {
    private final ReleaseIdentity identity;
    private final ReleaseEmailAuth emailAuth;

    ReleaseUserAuthController(ReleaseIdentity identity, ReleaseEmailAuth emailAuth) {
        this.identity = identity;
        this.emailAuth = emailAuth;
    }

    record Login(String email, String password) {
        @Override
        public String toString() {
            return "Login[redacted]";
        }
    }
    record Devices(List<ReleaseIdentity.Device> devices) {}
    record PasswordChange(String currentPassword, String newPassword) {
        @Override
        public String toString() {
            return "PasswordChange[redacted]";
        }
    }
    record CodeRequest(String email) {}
    record EmailRegistration(String email, String code, String password, String name) {
        @Override public String toString() { return "EmailRegistration[redacted]"; }
    }
    record EmailPasswordReset(String email, String code, String password) {
        @Override public String toString() { return "EmailPasswordReset[redacted]"; }
    }

    @GetMapping("/auth/email-options")
    ReleaseEmailAuth.Options emailOptions() {
        return emailAuth.options();
    }

    @PostMapping("/auth/register/code")
    Map<String, Boolean> registrationCode(HttpServletRequest request, @RequestBody CodeRequest body) {
        emailAuth.issue(request, ReleaseEmailAuth.Purpose.REGISTER, body.email());
        return Map.of("ok", true);
    }

    @PostMapping("/auth/register")
    Map<String, Boolean> register(HttpServletRequest request, @RequestBody(required = false) EmailRegistration body) {
        if (body == null) body = new EmailRegistration(null, null, null, null);
        emailAuth.register(request, body.email(), body.code(), body.password(), body.name());
        return Map.of("ok", true);
    }

    @PostMapping("/auth/password/reset/code")
    Map<String, Boolean> resetCode(HttpServletRequest request, @RequestBody CodeRequest body) {
        emailAuth.issue(request, ReleaseEmailAuth.Purpose.RESET, body.email());
        return Map.of("ok", true);
    }

    @PostMapping("/auth/password/reset")
    Map<String, Boolean> resetPassword(HttpServletRequest request, @RequestBody EmailPasswordReset body) {
        emailAuth.reset(request, body.email(), body.code(), body.password());
        return Map.of("ok", true);
    }

    @PostMapping("/auth/login")
    ReleaseIdentity.UserView login(HttpServletRequest request, HttpServletResponse response, @RequestBody Login body) {
        return identity.loginUser(request, response, body.email(), body.password());
    }

    @GetMapping({"/me", "/auth/me"})
    ReleaseIdentity.UserView me(HttpServletRequest request) {
        return identity.userMe(request);
    }

    @PostMapping("/auth/logout")
    Map<String, Boolean> logout(HttpServletRequest request, HttpServletResponse response) {
        identity.logoutUser(request, response);
        return Map.of("ok", true);
    }

    @PutMapping("/auth/password")
    Map<String, Boolean> changePassword(HttpServletRequest request, HttpServletResponse response, @RequestBody PasswordChange body) {
        identity.changeUserPassword(request, response, body.currentPassword(), body.newPassword());
        return Map.of("ok", true);
    }

    @GetMapping("/auth/devices")
    Devices devices(HttpServletRequest request) {
        return new Devices(identity.userDevices(request));
    }

    @DeleteMapping("/auth/devices/{id}")
    Map<String, Boolean> revokeDevice(HttpServletRequest request, @PathVariable UUID id) {
        identity.revokeUserDevice(request, id);
        return Map.of("ok", true);
    }

    @PostMapping("/auth/devices/revoke-others")
    Map<String, Boolean> revokeOtherDevices(HttpServletRequest request) {
        identity.revokeOtherUserDevices(request);
        return Map.of("ok", true);
    }
}
