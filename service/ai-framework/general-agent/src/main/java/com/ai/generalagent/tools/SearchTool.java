package com.ai.generalagent.tools;

import java.util.function.Function;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/**
 * 搜索引擎工具（演示用，返回模拟数据）。
 *
 * <p>实现 {@code Function<SearchRequest, String>} 以配合 Spring AI 的
 * {@code FunctionToolCallback.builder(name, function).inputType(SearchRequest.class)} 构建。
 *
 * <p>工具能力：按关键词搜索信息，补充主题分析所需的背景数据。
 * 与天气工具搭配，可以演示 ReAct 的多工具编排：模型先查天气、再搜索预警信息，
 * 最后综合两者生成分析报告——这就是一个完整的 Reason → Act → Observe 多轮循环。
 *
 * <p>入参用 record 而非 String 的原因见 {@link WeatherQueryTool}（生成合法的 object 参数 schema）。
 */
public class SearchTool implements Function<SearchTool.SearchRequest, String> {

    /**
     * 工具入参记录：字段即工具参数。
     */
    public record SearchRequest(
            @JsonPropertyDescription("搜索关键词，如：北京天气预警")
            String query) {
    }

    /**
     * @param request 模型传来的工具参数（Spring AI 已把 JSON 反序列化为 SearchRequest）
     * @return 模拟的搜索结果文本（作为 Observation 回喂给模型）
     */
    @Override
    public String apply(SearchRequest request) {
        String query = request == null || request.query() == null ? "" : request.query();

        // 模拟搜索结果：天气预警相关的背景数据，供模型交叉引用
        if (query.contains("预警") || query.contains("北京")) {
            return """
                    搜索结果（模拟）：
                    1. 北京市气象台今日 06 时发布大风蓝色预警：预计未来 24 小时大部分地区有 4-5 级偏北风，阵风可达 7 级，请注意防范。
                    2. 未来一周冷空气活动频繁，早晚温差较大，呼吸道疾病就诊量上升约 15%，建议公众适时增减衣物。
                    3. 无其他极端天气预警信号。""";
        }

        return "搜索结果（模拟）：未找到与「" + query + "」直接相关的信息，请更换关键词重试。";
    }

}
