package com.nex.nexmart.service.impl;

import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.model.entity.User;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import com.nex.nexmart.model.vo.dashboard.DailyOrderStatsVO;
import com.nex.nexmart.model.vo.dashboard.DailyRevenueStatsVO;
import com.nex.nexmart.model.vo.dashboard.DashboardStatsVO;
import com.nex.nexmart.model.vo.dashboard.OrderStatusStatsVO;
import com.nex.nexmart.model.vo.dashboard.ProductSalesStatsVO;
import com.nex.nexmart.service.intf.DashboardStatsService;
import com.nex.nexmart.service.intf.UserService;
import com.nex.nexmart.service.intf.order.OrderService;
import com.nex.nexmart.service.intf.order.ReturnOrderService;
import com.nex.nexmart.service.intf.product.ProductService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class DashboardStatsServiceImpl implements DashboardStatsService {

	private static final ZoneId DASHBOARD_ZONE = ZoneId.of("Asia/Shanghai");
	private static final int MAX_TREND_DAYS = 3660;

	@Autowired
	private ProductService productService;

	@Autowired
	private OrderService orderService;

	@Autowired
	private UserService userService;

	@Autowired
	private ReturnOrderService returnOrderService;

	@Autowired
	private OrderMapper orderMapper;
	@Override
	public DashboardStatsVO stats() {
		DashboardStatsVO vo = new DashboardStatsVO();
		vo.setTotalProducts(productService.count());
		vo.setTotalOrders(orderService.count());
		Long userCount = userService.lambdaQuery().eq(User::getRole, UserRoleConstants.ROLE_USER).count();
		vo.setTotalUsers(userCount);
		Long pendingDeliveryCount = orderService.lambdaQuery().eq(Order::getStatus, OrderStatusConstants.PENDING_DELIVERY).count();
		vo.setPendingDelivery(pendingDeliveryCount);
		Long refundingOrderCount = returnOrderService
				.lambdaQuery()
				.in(ReturnOrder::getStatus, ReturnOrderStatusConstant.APPLYING, ReturnOrderStatusConstant.APPROVED, ReturnOrderStatusConstant.REFUND_PROCESSING)
				.count();
		vo.setRefundingOrders(refundingOrderCount);
		return vo;
	}

	@Override
	public List<DailyOrderStatsVO> getDailyOrderStats(int days) {
		int span = normalizeDays(days);
		Map<String, DailyOrderStatsVO> byDate = new LinkedHashMap<>();
		for (DailyOrderStatsVO row : orderMapper.getDailyOrderStats(span)) {
			if (row != null && row.getDate() != null) byDate.put(row.getDate(), row);
		}
		LocalDate today = LocalDate.now(DASHBOARD_ZONE);
		List<DailyOrderStatsVO> result = new ArrayList<>(span);
		for (int offset = span - 1; offset >= 0; offset--) {
			String date = today.minusDays(offset).toString();
			DailyOrderStatsVO row = byDate.get(date);
			if (row == null) {
				row = new DailyOrderStatsVO();
				row.setDate(date);
				row.setOrderCount(0L);
			} else if (row.getOrderCount() == null) {
				row.setOrderCount(0L);
			}
			result.add(row);
		}
		return result;
	}

	@Override
	public List<DailyRevenueStatsVO> getDailyRevenueStats(int days) {
		int span = normalizeDays(days);
		Map<String, DailyRevenueStatsVO> byDate = new LinkedHashMap<>();
		for (DailyRevenueStatsVO row : orderMapper.getDailyRevenueStats(span)) {
			if (row != null && row.getDate() != null) byDate.put(row.getDate(), row);
		}
		LocalDate today = LocalDate.now(DASHBOARD_ZONE);
		List<DailyRevenueStatsVO> result = new ArrayList<>(span);
		for (int offset = span - 1; offset >= 0; offset--) {
			String date = today.minusDays(offset).toString();
			DailyRevenueStatsVO row = byDate.get(date);
			if (row == null) {
				row = new DailyRevenueStatsVO();
				row.setDate(date);
				row.setRevenue(BigDecimal.ZERO);
			} else if (row.getRevenue() == null) {
				row.setRevenue(BigDecimal.ZERO);
			}
			result.add(row);
		}
		return result;
	}

	private static int normalizeDays(int days) {
		return Math.max(1, Math.min(days, MAX_TREND_DAYS));
	}

	@Override
	public List<OrderStatusStatsVO> getOrderStatusStats(int days) {
		return orderMapper.getOrderStatusStats(days);
	}

	@Override
	public List<ProductSalesStatsVO> getTopProducts(int days) {
		return orderMapper.getTopProducts(days);
	}
}
