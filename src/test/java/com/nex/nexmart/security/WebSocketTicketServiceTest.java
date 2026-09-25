package com.nex.nexmart.security;

import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.UserMapper;
import com.nex.nexmart.model.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class WebSocketTicketServiceTest {
    @Test
    void ticketIsSingleUseAndBoundToLiveAccount() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        UserMapper users = mock(UserMapper.class);
        when(redis.opsForValue()).thenReturn(values);
        User admin = user(7L, 1);
        when(users.selectById(7L)).thenReturn(admin);
        WebSocketTicketService service = new WebSocketTicketService(redis, users);

        String ticket = service.issue(new SecurityUserDetails(admin), "order");
        verify(values).set(startsWith("NexMart:ws:ticket:"), eq("7:order"), any());
        when(values.getAndDelete("NexMart:ws:ticket:" + ticket))
                .thenReturn("7:order", (String) null);
        assertThat(service.consume(ticket, "order")).isSameAs(admin);
        assertThat(service.consume(ticket, "order")).isNull();
    }

    @Test
    void userCannotGetOrderTicketOrReuseChatTicketForOrderChannel() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        WebSocketTicketService service = new WebSocketTicketService(redis, mock(UserMapper.class));
        User user = user(8L, 0);
        assertThatThrownBy(() -> service.issue(new SecurityUserDetails(user), "order"))
                .isInstanceOf(BusinessException.class);
        String ticket = service.issue(new SecurityUserDetails(user), "cs");
        when(values.getAndDelete("NexMart:ws:ticket:" + ticket)).thenReturn("8:cs");
        assertThat(service.consume(ticket, "order")).isNull();
    }

    private User user(Long id, int role) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        user.setStatus(1);
        return user;
    }
}
