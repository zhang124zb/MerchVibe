package com.guangxu.studio.release.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/v1")
@Profile("release & admin-api")
class ReleaseAdminAuthController {
    private final ReleaseIdentity identity;

    ReleaseAdminAuthController(ReleaseIdentity identity) {
        this.identity = identity;
    }

    record Login(String email, String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    record PasswordChange(String currentPassword, String newPassword) {
        @Override public String toString() { return "PasswordChange[redacted]"; }
    }

    @PostMapping("/auth/login")
    ReleaseIdentity.AdminView login(HttpServletRequest request, HttpServletResponse response, @RequestBody Login body) {
        return identity.loginAdmin(request, response, body.email(), body.password());
    }

    @GetMapping({"/auth/me", "/me"})
    ReleaseIdentity.AdminView me(HttpServletRequest request) {
        return identity.adminMe(request);
    }

    @PostMapping("/auth/password/change")
    Map<String, Boolean> changePassword(HttpServletRequest request, HttpServletResponse response, @RequestBody PasswordChange body) {
        identity.changeAdminPassword(request, response, body.currentPassword(), body.newPassword());
        return Map.of("changed", true);
    }

    @PostMapping("/auth/logout")
    Map<String, Boolean> logout(HttpServletRequest request, HttpServletResponse response) {
        identity.logoutAdmin(request, response);
        return Map.of("ok", true);
    }
}
