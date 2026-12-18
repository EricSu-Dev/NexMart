package com.nex.nexmart.model.dto.product;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

@Data
public class ProductDTO {

    @NotNull(message = "分类不能为空")
    private Long categoryId;

    @NotBlank(message = "商品名称不能为空")
    private String name;

    private String description;

    @NotNull(message = "价格不能为空")
    @DecimalMin(value = "0.01", message = "价格必须大于 0")
    private BigDecimal price;

    @Min(value = 0, message = "库存不能为负数")
    private Integer stock;

    @Min(value = 0, message = "原始库存不能为负数")
    private Integer originalStock;

    private List<@Valid SpecStockSnapshot> originalSpecStocks;

    public record SpecStockSnapshot(@NotNull(message = "原始规格ID不能为空") Long id,
                                    @NotNull(message = "原始规格库存不能为空")
                                    @Min(value = 0, message = "原始规格库存不能为负数") Integer stock) {}

    private String coverUrl;

    private Integer status;

	private List<@Valid ProductSpecDTO> productSpecList;

	//前端不传递默认是0
	private Integer hasSpec = 0; // 0=无规格 1=有规格


}
