package dev.codetui.syntax.identity;

import dev.codetui.syntax.security.DeviceSessionService;
import jakarta.servlet.http.*;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
class AccountController {
    private final DeviceSessionService devices;
    private final org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService grants;
    AccountController(DeviceSessionService devices,
                      org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService grants) {
        this.devices = devices;
        this.grants = grants;
    }

    @GetMapping("/api/v1/me") @ResponseBody
    DeviceSessionService.Principal me(@RequestHeader(value="Authorization", defaultValue="") String header) {
        return devices.require(header.startsWith("Bearer ") ? header.substring(7) : null, "learning");
    }

    private UUID account(Principal principal) {
        UUID id = UUID.fromString(principal.getName());
        if (!devices.active(id)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return id;
    }

    @GetMapping("/consent")
    String consent(Principal user, @RequestParam("client_id") String client, @RequestParam("state") String state,
                   Model model) {
        var grant = grants.findByToken(state, new org.springframework.security.oauth2.server.authorization.OAuth2TokenType("state"));
        if (grant == null || !user.getName().equals(grant.getPrincipalName()) || !client.equals(grant.getRegisteredClientId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var request = grant.<org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest>getAttribute(
                org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest.class.getName());
        model.addAttribute("account", account(user));
        model.addAttribute("client", client);
        model.addAttribute("state", state);
        model.addAttribute("scopes", request.getScopes());
        return "consent";
    }

    @GetMapping("/account")
    String page(Principal user, Model model) {
        UUID id = account(user);
        model.addAttribute("account", id);
        model.addAttribute("devices", devices.devices(id));
        return "account";
    }

    @PostMapping("/account/revoke")
    String revoke(Principal user, @RequestParam("deviceId") UUID device) {
        devices.revoke(account(user), device);
        return "redirect:/account";
    }

    @PostMapping("/account/delete")
    String delete(Principal user, HttpSession session) {
        devices.delete(account(user));
        return logout(session);
    }

    @PostMapping("/account/logout")
    String logout(HttpSession session) {
        session.invalidate();
        return "redirect:/login/page";
    }
}
