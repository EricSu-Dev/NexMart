package com.nex.nexmart.security;

import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.UserMapper;
import com.nex.nexmart.model.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WebSocketTicketService {
    private static final String PREFIX = "NexMart:ws:ticket:";
    private static final Duration TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redisTemplate;
    private final UserMapper userMapper;

    public String issue(SecurityUserDetails principal, String channel) {
        if (!"cs".equals(channel) && !"order".equals(channel)) {
            throw new BusinessException("未知的 WebSocket 通道");
        }
        User user = principal.getUser();
        if ("order".equals(channel) && !isAdmin(user)) {
            throw new BusinessException("无权订阅订单通知");
        }
        String ticket = UUID.randomUUID().toString();
        redisTemplate.opsForValue().set(PREFIX + ticket, user.getId() + ":" + channel, TTL);
        return ticket;
    }

    public User consume(String ticket, String channel) {
        if (ticket == null || !ticket.matches("[0-9a-fA-F-]{36}")) return null;
        String value = redisTemplate.opsForValue().getAndDelete(PREFIX + ticket);
        if (value == null) return null;
        String[] parts = value.split(":", 2);
        if (parts.length != 2 || !channel.equals(parts[1])) return null;
        try {
            User user = userMapper.selectById(Long.valueOf(parts[0]));
            if (user == null || !Integer.valueOf(1).equals(user.getStatus())) return null;
            if ("order".equals(channel) && !isAdmin(user)) return null;
            return user;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static boolean isAdmin(User user) {
        return UserRoleConstants.ROLE_ADMIN.equals(user.getRole())
                || UserRoleConstants.ROLE_BOSS.equals(user.getRole());
    }
}
