package dev.codetui.syntax.quota;

import dev.codetui.syntax.security.DeviceSessionService;
import dev.codetui.syntax.ai.OfficialService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class QuotaController {
    private final DeviceSessionService devices;
    private final OfficialService service;

    QuotaController(DeviceSessionService devices, OfficialService service) {
        this.devices = devices;
        this.service = service;
    }

    @GetMapping("/api/v1/quota")
    Ledger.Quota quota(@RequestHeader(value="Authorization", defaultValue="") String header) {
        return service.quota(devices.require(header.startsWith("Bearer ") ? header.substring(7) : null, "quota.read"));
    }
}
