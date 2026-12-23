package com.nex.nexmart.service.impl.home;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.config.SecurityConfig;
import com.nex.nexmart.controller.spring.ai.AiChatController;
import com.nex.nexmart.controller.user.home.UserHomeSectionController;
import com.nex.nexmart.mapper.base.UserMapper;
import com.nex.nexmart.model.entity.User;
import com.nex.nexmart.model.vo.home.HomeVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.security.JwtAuthenticationFilter;
import com.nex.nexmart.security.JwtUtil;
import com.nex.nexmart.service.ai.AiHomeRecommendationService;
import com.nex.nexmart.service.intf.home.HomeSectionService;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class HomeSectionAccessTest {
	@Test
	void onlyTheExactPublicReadWorksWithoutAuthenticationAndItIgnoresCredentials() throws Exception {
		try (var context = new AnnotationConfigWebApplicationContext()) {
			context.setServletContext(new MockServletContext());
			context.register(Web.class);
			context.refresh();
			var mvc = MockMvcBuilders.webAppContextSetup(context)
					.addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
			var calls = context.getBean(Calls.class);
			var mapper = context.getBean(ObjectMapper.class);
			String path = "/api/user/home/section";

			var guest = mvc.perform(get(path + "/public")).andReturn().getResponse();
			assertEquals(200, guest.getStatus());
			var publicData = mapper.readTree(guest.getContentAsByteArray()).path("data");
			assertFalse(publicData.path("personalizedRecommendations").asBoolean());
			assertEquals(99, publicData.path("recommendations").get(0).path("id").asLong());

			var withToken = mvc.perform(get(path + "/public").header("Authorization", "Bearer account7")).andReturn().getResponse();
			assertEquals(200, withToken.getStatus());
			assertEquals(publicData, mapper.readTree(withToken.getContentAsByteArray()).path("data"));
			assertEquals(Arrays.asList(null, null), calls.homeUsers);

			assertEquals(401, mvc.perform(post(path + "/public")).andReturn().getResponse().getStatus());
			assertEquals(401, mvc.perform(get(path + "/public/other")).andReturn().getResponse().getStatus());
			assertEquals(401, mvc.perform(get(path)).andReturn().getResponse().getStatus());
			assertEquals(401, mvc.perform(get("/api/ai/home-recommendation/70")).andReturn().getResponse().getStatus());
			assertEquals(401, mvc.perform(post("/api/ai/home-recommendation/70")).andReturn().getResponse().getStatus());
			assertEquals(401, mvc.perform(post(path + "/recommendations/70/feedback")
					.contentType("application/json").content("{\"reason\":\"PRICE_TOO_HIGH\"}")).andReturn().getResponse().getStatus());
			assertTrue(calls.feedback.isEmpty());

			var owned = mvc.perform(get(path).param("userId", "999").header("Authorization", "Bearer account7"))
					.andReturn().getResponse();
			assertEquals(200, owned.getStatus());
			var ownedData = mapper.readTree(owned.getContentAsByteArray()).path("data");
			assertTrue(ownedData.path("personalizedRecommendations").asBoolean());
			assertEquals(70, ownedData.path("recommendations").get(0).path("id").asLong());
			assertEquals(Arrays.asList(null, null, 7L), calls.homeUsers);

			var reason = mvc.perform(get("/api/ai/home-recommendation/70").header("Authorization", "Bearer account7"))
					.andReturn().getResponse();
			assertEquals(200, reason.getStatus());
			var explanation = mapper.readTree(reason.getContentAsByteArray()).path("data");
			assertEquals("PERSONALIZED", explanation.path("source").asText());
			assertTrue(explanation.path("facts").get(0).asText().contains("当前收藏"));
			assertTrue(explanation.path("explanation").isNull());

			assertEquals(200, mvc.perform(post(path + "/recommendations/70/feedback")
					.header("Authorization", "Bearer account7").contentType("application/json")
					.content("{\"reason\":\"PRICE_TOO_HIGH\"}")).andReturn().getResponse().getStatus());
			assertEquals(List.of(List.of(7L, 70L, HomeSectionService.RecommendationFeedbackReason.PRICE_TOO_HIGH)), calls.feedback);
		}
	}

	@Configuration(proxyBeanMethods = false)
	@EnableWebMvc
	@Import(SecurityConfig.class)
	static class Web {
		@Bean ObjectMapper json() { return new ObjectMapper(); }
		@Bean Calls calls() { return new Calls(); }

		@Bean JwtAuthenticationFilter jwtAuthenticationFilter() {
			var tokens = new JwtUtil() {
				@Override public boolean validateToken(String token) { return "account7".equals(token); }
				@Override public Long getUserId(String token) { return 7L; }
				@Override public String getRole(String token) { return "ROLE_USER"; }
			};
			var users = (UserMapper) Proxy.newProxyInstance(UserMapper.class.getClassLoader(),
					new Class<?>[]{UserMapper.class}, (proxy, method, args) -> {
						assertEquals(7L, args[0]);
						var user = new User();
						user.setId(7L);
						user.setStatus(1);
						user.setRole(UserRoleConstants.ROLE_USER);
						return user;
					});
			return new JwtAuthenticationFilter(tokens, users);
		}

		@Bean HomeSectionService homeSectionService(Calls calls) {
			return (HomeSectionService) Proxy.newProxyInstance(HomeSectionService.class.getClassLoader(),
					new Class<?>[]{HomeSectionService.class}, (proxy, method, args) -> switch (method.getName()) {
						case "getHome" -> {
							Long owner = (Long) args[0];
							calls.homeUsers.add(owner);
							var home = new HomeVO();
							home.setPersonalizedRecommendations(owner != null);
							home.setRecommendations(List.of(ProductVO.builder().id(owner == null ? 99L : 70L).build()));
							yield home;
						}
						case "getRecommendations" -> {
							assertEquals(7L, args[0]);
							yield new HomeSectionService.Recommendations(
									List.of(ProductVO.builder().id(70L).name("示例耳机").build()),
									Map.of(70L, new HomeSectionService.RecommendationBasis(HomeSectionService.RecommendationSource.PERSONALIZED,
											List.of(HomeSectionService.PreferenceSignal.FAVORITE))));
						}
						case "submitRecommendationFeedback" -> {
							calls.feedback.add(List.of(args));
							yield null;
						}
						default -> throw new AssertionError(method);
					});
		}

		@Bean UserHomeSectionController userHomeSectionController(HomeSectionService service) {
			return new UserHomeSectionController(service);
		}

		@Bean AiChatController aiChatController(HomeSectionService service, ObjectMapper json) {
			var reasons = new AiHomeRecommendationService(service, null, json, new com.nex.nexmart.service.impl.home.CategoryRepurchasePolicy(), null);
			return new AiChatController(null, null, null, null, null, reasons, null, null,
					null, null, null, null, json);
		}
	}

	static class Calls {
		final List<Long> homeUsers = new ArrayList<>();
		final List<List<Object>> feedback = new ArrayList<>();
	}
}
