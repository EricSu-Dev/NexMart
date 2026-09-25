package com.nex.nexmart.service.impl.order;

import com.alipay.api.AlipayClient;
import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.config.properties.AlipayProperties;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.PaymentMapper;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.dto.order.ReturnApplyDTO;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import com.nex.nexmart.service.intf.coupon.CouponUserService;
import com.nex.nexmart.service.intf.order.OrderItemService;
import com.nex.nexmart.service.intf.order.PaymentService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.websocket.WebSocketSessionManager;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RefundGuardTest {
    @Test
    void applicationWithMissingCompletionTimeReturnsBusinessError() {
        OrderMapper orders = mock(OrderMapper.class);
        OrderItemService items = mock(OrderItemService.class);
        Order order = new Order();
        order.setId(1L);
        order.setUserId(2L);
        order.setStatus(OrderStatusConstants.COMPLETED);
        OrderItem item = new OrderItem();
        item.setOrderId(1L);
        when(orders.selectById(1L)).thenReturn(order);
        when(items.getById(3L)).thenReturn(item);
        ReturnApplyDTO dto = new ReturnApplyDTO();
        dto.setOrderItemId(3L);
        ReturnOrderServiceImpl service = new ReturnOrderServiceImpl(mock(PaymentService.class), items,
                orders, mock(WebSocketSessionManager.class));

        assertThatThrownBy(() -> service.apply(1L, dto, 2L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("完成时间");
    }

    @Test
    void cumulativeRefundCannotExceedOriginalPayment() {
        ReturnOrderMapper returns = mock(ReturnOrderMapper.class);
        OrderMapper orders = mock(OrderMapper.class);
        PaymentMapper payments = mock(PaymentMapper.class);
        AlipayClient alipay = mock(AlipayClient.class);
        ReturnOrder ret = ReturnOrder.builder().id(1L).orderId(2L)
                .status(ReturnOrderStatusConstant.REFUND_PROCESSING)
                .actualRefundAmount(new BigDecimal("6.00")).build();
        Order order = new Order();
        order.setId(2L);
        Payment payment = new Payment();
        payment.setOrderId(2L);
        payment.setStatus(1);
        payment.setAmount(new BigDecimal("10.00"));
        payment.setRefundedAmount(new BigDecimal("5.00"));
        when(returns.selectById(1L)).thenReturn(ret);
        when(orders.selectOne(any())).thenReturn(order);
        when(payments.selectForUpdateByOrderId(2L)).thenReturn(payment);
        PaymentServiceImpl service = new PaymentServiceImpl(mock(AlipayProperties.class), alipay,
                orders, mock(OrderItemService.class), mock(ProductService.class), returns,
                mock(WebSocketSessionManager.class), mock(CouponUserService.class));
        ReflectionTestUtils.setField(service, "baseMapper", payments);

        assertThatThrownBy(() -> service.refund(1L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("剩余可退");
        verifyNoInteractions(alipay);
    }
}
