package dev.codetui.syntax.quota;

import dev.codetui.syntax.security.DeviceSessionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class QuotaController {
    private final DeviceSessionService devices;
    private final Ledger ledger;

    QuotaController(DeviceSessionService devices, Ledger ledger) {
        this.devices = devices;
        this.ledger = ledger;
    }

    @GetMapping("/api/v1/quota")
    Ledger.Quota quota(@RequestHeader(value="Authorization", defaultValue="") String header) {
        return ledger.quota(devices.require(header.startsWith("Bearer ") ? header.substring(7) : null, "quota.read"));
    }
}
