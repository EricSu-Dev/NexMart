package com.nex.nexmart.model.dto.product;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class ProductSpecDTO {
	// 修改已有规格时传入详情返回的 ID，新增时留空。
	private Long id;
	@NotBlank(message = "规格名称不能为空")
	private String specName;
	@Min(value = 0, message = "规格排序必须在0～127之间")
	@Max(value = 127, message = "规格排序必须在0～127之间")
	private Integer sort = 0;
	@Min(value = 0, message = "原始规格库存不能为负数")
	private Integer originalStock;
	@NotNull(message = "规格库存不能为空")
	@Min(value = 0, message = "规格库存不能为负数")
	private Integer stock;

}
