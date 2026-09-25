package com.nex.nexmart.controller.common;

import com.nex.nexmart.common.Result;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.security.WebSocketTicketService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/common/ws-ticket")
@RequiredArgsConstructor
public class WebSocketTicketController {
    private final WebSocketTicketService tickets;

    @PostMapping
    public Result<Map<String, String>> issue(@RequestParam String channel,
                                              @AuthenticationPrincipal SecurityUserDetails principal) {
        return Result.success(Map.of("ticket", tickets.issue(principal, channel)));
    }
}
