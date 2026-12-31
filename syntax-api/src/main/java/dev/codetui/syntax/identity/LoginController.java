package dev.codetui.syntax.identity;

import jakarta.servlet.http.*;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
@RequestMapping("/login")
public class LoginController {
    private record User(UUID account, String provider, String subject) {}

    static String githubId(HttpSession session, UUID account) {
        if (session.getAttribute("user") instanceof User u && u.account().equals(account)
                && "github".equals(u.provider())) return u.subject();
        return null;
    }
    private record Binding(User user, String expected, Instant expires) {}
    private record Pending(OAuth2AuthorizationRequest auth, Instant expires, boolean management) {}
    private final IdentityService identities;
    private final MailSender mail;
    private final LoginLimits limits;
    private final GithubLogin github;

    private final Clock clock;

    private final Optional<LocalManagement> localManagement;
    LoginController(IdentityService identities, MailSender mail, LoginLimits limits, GithubLogin github,
                    Optional<Clock> clock, Optional<LocalManagement> localManagement) {
        this.localManagement = localManagement;
        this.clock = clock.orElseGet(Clock::systemUTC);
        this.identities = identities;
        this.mail = mail;
        this.limits = limits;
        this.github = github;
    }

    @GetMapping("/page")
    String page(HttpSession session, Model model) {
        model.addAttribute("github", github.enabled());
        model.addAttribute("mail", mail.enabled());
        if (session.getAttribute("user") instanceof User user) model.addAttribute("account", user.account());
        if (session.getAttribute("binding") instanceof Binding binding && clock.instant().isBefore(binding.expires())) {
            model.addAttribute("step", binding.expected());
        }
        return "login";
    }

    @PostMapping("/email/start")
    String start(@RequestParam(value="email", defaultValue="") String email, HttpServletRequest request) {
        mail.start(email, request.getRemoteAddr(), request.getSession().getId());
        return "redirect:/login/page";
    }

    @PostMapping("/email/verify")
    void verify(@RequestParam(value="email", defaultValue="") String input,
                @RequestParam(value="code", defaultValue="") String code,
                HttpServletRequest request, HttpServletResponse response) {
        String email = MailSender.address(input);
        var session = request.getSession();
        synchronized (session) {
            if (rejectExpiredBinding(request, response)) return;
            if (email == null || !limits.verify(email, request.getRemoteAddr(), code, session.getId())) {
                response.setStatus(403);
                return;
            }
            finish("email", email, request, response);
        }
    }

    @PostMapping("/bind")
    void bind(HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession();
        synchronized (session) {
            request.changeSessionId();
            if (!(session.getAttribute("user") instanceof User user)) {
                response.setStatus(403);
                return;
            }
            session.removeAttribute("pending");
            session.setAttribute("binding", new Binding(user, user.provider(), clock.instant().plusSeconds(300)));
            home(response);
        }
    }

    @PostMapping("/github")
    void begin(HttpServletRequest request, HttpServletResponse response) {
        begin(request,response,false);
    }

    void begin(HttpServletRequest request, HttpServletResponse response, boolean management) {
        var session = request.getSession();
        synchronized (session) {
            if (rejectExpiredBinding(request, response)) return;
            var auth = github.begin(request);
            if (auth == null || (session.getAttribute("binding") instanceof Binding b && !"github".equals(b.expected()))) {
                response.setStatus(403);
                return;
            }
            session.setAttribute("pending", new Pending(auth, clock.instant().plusSeconds(300), management));
            response.setStatus(302);
            response.setHeader("Location", auth.getAuthorizationRequestUri());
        }
    }

    @GetMapping("/github/callback")
    String callback(HttpServletRequest request, HttpServletResponse response, Model model) {
        var session = request.getSession();
        synchronized (session) {
            response.setHeader("Referrer-Policy", "no-referrer");
            String expired = "登录请求已过期或无效，请重试。";
            String failed = "GitHub 登录失败，请重试。";
            if (rejectExpiredBinding(request, response) || !(session.getAttribute("pending") instanceof Pending p)
                    || !p.auth().getState().equals(single(request, "state")) || !clock.instant().isBefore(p.expires())) {
                return problem(session, response, model, expired);
            }
            session.removeAttribute("pending");
            if (request.getParameter("error") != null) {
                return problem(session, response, model, "access_denied".equals(single(request, "error"))
                        ? "已取消 GitHub 登录，可重试。" : failed);
            }
            String code = single(request, "code");
            if (code.isBlank()) return problem(session, response, model, failed);
            String subject;
            try {
                subject = github.subject(p.auth(), code);
            } catch (RuntimeException failure) {
                return problem(session, response, model, failed);
            }
            if (!clock.instant().isBefore(p.expires())) return problem(session, response, model, expired);
            if (p.management()) session.setAttribute("resume", "/manage");
            finish("github", subject, request, response);
            return response.getStatus() == 403 ? problem(session, response, model, failed) : null;
        }
    }

    private String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        return values != null && values.length == 1 ? values[0] : "";
    }

    private String problem(HttpSession session, HttpServletResponse response, Model model, String message) {
        response.setStatus(403);
        model.addAttribute("problem", message);
        return page(session, model);
    }

    private boolean rejectExpiredBinding(HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession();
        if (!(session.getAttribute("binding") instanceof Binding b) || clock.instant().isBefore(b.expires())) {
            return false;
        }
        session.removeAttribute("binding");
        session.removeAttribute("pending");
        request.changeSessionId(); // Invalidate email codes issued during binding, too.
        response.setStatus(403);
        return true;
    }

    private void finish(String provider, String subject, HttpServletRequest request, HttpServletResponse response) {
        // Verification may have crossed the deadline.
        if (rejectExpiredBinding(request, response)) return;
        var session = request.getSession();
        session.removeAttribute("pending");
        boolean signingIn = session.getAttribute("binding") == null;
        if (session.getAttribute("binding") instanceof Binding b) {
            User user = b.user();
            if (!provider.equals(b.expected())
                    || !user.equals(session.getAttribute("user"))
                    || !user.account().equals(identities.owner(user.provider(), user.subject()))) {
                response.setStatus(403);
                return;
            }
            if (provider.equals(user.provider())) {
                if (!subject.equals(user.subject())) {
                    response.setStatus(403);
                    return;
                }
                String other = provider.equals("email") ? "github" : "email";
                session.setAttribute("binding", new Binding(user, other, b.expires()));
            } else {
                session.removeAttribute("binding");
                if (!identities.bind(user.account(), provider, subject)) {
                    response.setStatus(403);
                    return;
                }
            }
        } else {
            UUID id = identities.resolve(provider, subject);
            session.setAttribute("user", new User(id, provider, subject));
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(id.toString(), null, List.of()));
            SecurityContextHolder.setContext(context);
            new HttpSessionSecurityContextRepository().saveContext(context, request, response);
        }
        request.changeSessionId();
        new HttpSessionCsrfTokenRepository().saveToken(null, request, response);
        session.setAttribute("loginTime", clock.instant());
        if (signingIn && "github".equals(provider) && session.getAttribute("user") instanceof User user)
            localManagement.ifPresent(local -> local.signedIn(session, user.account()));
        if (session.getAttribute("resume") instanceof String location) {
            session.removeAttribute("resume");
            response.setStatus(302);
            response.setHeader("Location", location);
        } else if (session.getAttribute("binding") == null) {
            response.setStatus(302);
            response.setHeader("Location", "/account");
        } else home(response);
    }

    private void home(HttpServletResponse response) {
        response.setStatus(302);
        response.setHeader("Location", "/login/page");
    }
}
