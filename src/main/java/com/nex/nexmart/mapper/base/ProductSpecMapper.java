package com.nex.nexmart.mapper.base;

import com.nex.nexmart.model.entity.product.ProductSpec;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
* @author Eric
* @description 针对表【product_spec(商品规格)】的数据库操作Mapper
* @createDate 2026-03-29 22:35:09
* @Entity com.nex.nexmart.model.entity.product.ProductSpec
*/
public interface ProductSpecMapper extends BaseMapper<ProductSpec> {

	// 与 product_spec.spec_name 的排序规则一致。
	@Select("""
			<script>
			SELECT COUNT(DISTINCT names.spec_name) FROM (
			<foreach collection="names" item="name" separator=" UNION ALL ">
				SELECT CAST(#{name} AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_0900_ai_ci AS spec_name
			</foreach>
			) names
			</script>
			""")
	int countDistinctSpecNames(@Param("names") List<String> names);

}




