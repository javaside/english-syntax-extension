package dev.codetui.syntax.admin;

import jakarta.servlet.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.springframework.http.HttpStatus.*;

@Controller
@RequestMapping("/admin")
class AdminController {
    private final AdminSecurity security;
    private final JdbcTemplate db;
    private final boolean local;
    AdminController(AdminSecurity security,JdbcTemplate db,org.springframework.core.env.Environment env) {
        local=env.matchesProfiles("local");
        this.security=security;
        this.db=db;
    }

    @GetMapping("/login") String page() { return "admin"; }
    @PostMapping("/login")
    String login(@RequestParam("password") String password,HttpServletRequest request,HttpServletResponse response) {
        security.login(password,request,response);
        return "redirect:/admin/usage";
    }
    @PostMapping("/logout") @ResponseStatus(NO_CONTENT)
    void logout(HttpServletRequest request,HttpServletResponse response) { security.logout(request,response); }

    @GetMapping("/usage") @ResponseBody
    Map<String,Object> usage() {
        return db.queryForMap("""
                select coalesce(used,0) as used,coalesce(reserved,0) as reserved,coalesce(version,0) as version,
                       coalesce(site_limit,0) as budget,
                       case when paused or pressure='ALL' then 'ALL'
                            when preload_paused then 'PRELOAD' else pressure end as level
                from (select 1) anchor left join quota_active on true left join quota_policy using(version)
                left join quota_bucket on kind='SITE' and owner='00000000-0000-0000-0000-000000000000'
                     and day=(now() at time zone 'UTC')::date
                cross join lateral budget_level(coalesce(used,0)::numeric+coalesce(reserved,0),site_limit) pressure
                """);
    }

    private void audit(String action,UUID target,Long previous,Long version) {
        if(db.update("insert into admin_audit(operator,action,target,previous_version,version) values (?,?,?,?,?)",
                security.operator,action,target,previous,version)!=1) throw new IllegalStateException();
    }

    enum Level { OPEN, PRELOAD, ALL }
    @PostMapping("/pause") @ResponseStatus(NO_CONTENT) @Transactional
    public void pause(@RequestParam("level") Level level) {
        if(local && level!=Level.ALL) throw new ResponseStatusException(FORBIDDEN);
        if(db.update("update quota_active set paused=?,preload_paused=?,emergency=?",level==Level.ALL,level!=Level.OPEN,level==Level.ALL)!=1)
            throw new ResponseStatusException(CONFLICT);
        audit(level.name(),null,null,db.queryForObject("select version from quota_active",Long.class));
    }

    @PostMapping("/accounts/{id}/disable") @ResponseStatus(NO_CONTENT) @Transactional
    public void disable(@PathVariable("id") UUID id) {
        if(db.update("update accounts set disabled=true where public_id=?",id)!=1) throw new ResponseStatusException(NOT_FOUND);
        db.update("update devices set revoked=true where account_id=?",id);
        audit("DISABLE",id,null,null);
    }

    @PostMapping("/devices/{id}/revoke") @ResponseStatus(NO_CONTENT) @Transactional
    public void revoke(@PathVariable("id") UUID id) {
        if(db.update("update devices set revoked=true where id=?",id)!=1) throw new ResponseStatusException(NOT_FOUND);
        audit("REVOKE",id,null,null);
    }

    // Only activate immutable, pre-reviewed rows. Initial activation starts paused.
    @PostMapping("/policies") @ResponseStatus(NO_CONTENT) @Transactional
    public void activate(@RequestParam("expected") long expected,@RequestParam("version") long version) {
        if(local) throw new ResponseStatusException(FORBIDDEN);
        if(expected<0 || version<=expected) throw new ResponseStatusException(CONFLICT);
        int updated=expected==0 ? db.update("""
                insert into quota_active(version,paused) select version,true from quota_policy where version=?
                on conflict do nothing
                """,version) : db.update("""
                update quota_active set version=? where version=? and exists(select from quota_policy where version=?)
                """,version,expected,version);
        if(updated!=1) throw new ResponseStatusException(CONFLICT);
        audit("POLICY",null,expected,version);
    }
}
