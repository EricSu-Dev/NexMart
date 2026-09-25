package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.PromotionMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.order.Order;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiContextOrderTest {
	@Test
	void specifiedOrderNumberIsScopedToCurrentUser() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
		OrderMapper orders = mock(OrderMapper.class);
		AiContextService service = new AiContextService(mock(ProductMapper.class), orders,
				mock(CouponUserMapper.class), mock(UserPointsMapper.class),
				mock(PromotionMapper.class), mock(SeckillActivityMapper.class));
		Order order = new Order();
		order.setOrderNo("SK202609230001");
		order.setFinalAmount(new BigDecimal("99.00"));
		order.setStatus(2);
		when(orders.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order);

		assertTrue(service.queryOrder(7L, "SK202609230001").contains("待发货"));
		@SuppressWarnings("unchecked")
		var wrapper = org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
		verify(orders).selectOne(wrapper.capture());
		wrapper.getValue().getSqlSegment();
		assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue(7L));
		assertTrue(wrapper.getValue().getParamNameValuePairs().containsValue("SK202609230001"));
		verify(orders, never()).selectList(any());
	}
}
