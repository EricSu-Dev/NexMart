package com.nex.nexmart.mapper.base;

import com.nex.nexmart.model.entity.order.OrderItem;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
* @author Eric
* @description 针对表【order_item(订单明细表)】的数据库操作Mapper
* @createDate 2026-03-26 12:43:23
* @Entity com.nex.nexmart.model.entity.order.OrderItem
*/
public interface OrderItemMapper extends BaseMapper<OrderItem> {

	@Select("""
			SELECT item.id FROM order_item item
			JOIN `order` orders ON orders.id = item.order_id
			WHERE item.product_id = #{productId}
			  AND orders.status IN (#{pendingPayment}, #{pendingDelivery}, #{pendingReceipt})
			LIMIT 1 FOR UPDATE
			""")
	Long selectUnfinishedOrderItemForUpdate(@Param("productId") Long productId,
			@Param("pendingPayment") int pendingPayment, @Param("pendingDelivery") int pendingDelivery,
			@Param("pendingReceipt") int pendingReceipt);

	@Select("""
			<script>
			SELECT item.id FROM order_item item
			JOIN `order` orders ON orders.id = item.order_id
			WHERE item.product_id = #{productId}
			  AND orders.status = #{pendingPayment}
			  AND orders.seckill_item_id IS NULL
			<if test="specNames != null and !specNames.isEmpty()">
			  AND item.spec_name IN
			  <foreach collection="specNames" item="name" open="(" separator="," close=")">#{name}</foreach>
			</if>
			LIMIT 1
			</script>
			""")
	Long selectPendingStockRestoreItem(@Param("productId") Long productId, @Param("pendingPayment") int pendingPayment,
			@Param("specNames") List<String> specNames);

	@Select("""
			SELECT item.product_id
			FROM order_item item
			JOIN `order` orders ON orders.id = item.order_id
			WHERE orders.user_id = #{userId} AND orders.status = #{completedStatus}
			  AND COALESCE(orders.complete_time, orders.created_at) >= #{since}
			  AND item.product_id IS NOT NULL
			  AND NOT EXISTS (
			      SELECT 1 FROM return_order refund
			      WHERE refund.order_item_id = item.id AND refund.status = #{refundedStatus}
			  )
			GROUP BY item.product_id
			ORDER BY MAX(COALESCE(orders.complete_time, orders.created_at)) DESC, item.product_id DESC
			LIMIT 50
			""")
	List<Long> selectRecentPurchasedProductIds(@Param("userId") Long userId,
	                                           @Param("completedStatus") int completedStatus,
	                                           @Param("refundedStatus") int refundedStatus,
	                                           @Param("since") LocalDateTime since);
}




