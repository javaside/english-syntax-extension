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
    private static final tools.jackson.databind.json.JsonMapper JSON=tools.jackson.databind.json.JsonMapper.builder().build();
    private final DeviceSessionService devices;
    private final org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService grants;
    private final dev.codetui.syntax.ai.OfficialService service;
    private final java.util.Optional<LocalConsole> console;
    AccountController(DeviceSessionService devices, dev.codetui.syntax.ai.OfficialService service,
                      java.util.Optional<LocalConsole> console,
                      org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService grants) {
        this.service = service;
        this.console = console;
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
                   HttpSession session, Model model) {
        var grant = grants.findByToken(state, new org.springframework.security.oauth2.server.authorization.OAuth2TokenType("state"));
        if (grant == null || !user.getName().equals(grant.getPrincipalName()) || !client.equals(grant.getRegisteredClientId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var request = grant.<org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest>getAttribute(
                org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest.class.getName());
        UUID id=account(user);
        model.addAttribute("account",id);
        model.addAttribute("github",LoginController.githubId(session,id));
        model.addAttribute("client", client);
        model.addAttribute("state", state);
        model.addAttribute("scopes", request.getScopes());
        String suppliers=grant.getAttribute("supplierScope");
        var recipients=new java.util.ArrayList<String>();
        for(var pair:JSON.readTree(suppliers)) {
            String provider=pair.get(0).asString();
            String base=dev.codetui.syntax.ai.ManagedProfiles.publicBase(pair.get(1).asString());
            recipients.add(base+" · "+("deepseek".equals(provider)?"DeepSeek":provider));
        }
        model.addAttribute("suppliers",recipients);
        return "consent";
    }

    private void navigation(Principal user,HttpServletRequest request,Model model) {
        model.addAttribute("operator",user!=null && console.filter(c->c.operator(request,user)).isPresent());
    }

    @GetMapping("/") String home(Principal user,HttpServletRequest request,Model model) {
        navigation(user,request,model);
        model.addAttribute("signedIn",user!=null);
        return "home";
    }
    @GetMapping("/sample") String sample() { return "sample"; }

    @GetMapping("/account")
    String page(Principal user,HttpSession session,HttpServletRequest request,Model model) {
        navigation(user,request,model);
        UUID id = account(user);
        String github=LoginController.githubId(session,id);
        model.addAttribute("github",github);
        var summary=service.summary(id);
        model.addAttribute("summary",summary);
        model.addAttribute("status",switch(summary.quota().serviceStatus()) {
            case AVAILABLE -> "服务可用 · 请在插件中开始解析";
            case NOT_CONFIGURED -> "服务尚未开通，请联系运营者，无需重复登录";
            case PAUSED -> switch(summary.quota().limitReason()) {
                case "SCOPE" -> "服务对此账号已暂停，尚未开通，请核对试用账号或联系管理员";
                case "COOLDOWN" -> "连续中断，账号已暂停，请一小时后再试";
                case null, default -> "服务已暂停或暂不可用，请稍后刷新，无需重新登录";
            };
            case EXHAUSTED -> ("SITE".equals(summary.quota().limitReason()) ? "全站预算" : "个人积分")+"不足以预留一次解析，请等待重置或联系管理员";
        });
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
