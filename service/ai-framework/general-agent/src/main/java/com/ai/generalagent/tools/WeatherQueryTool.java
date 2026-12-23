package com.ai.generalagent.tools;

import java.util.function.Function;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/**
 * 天气查询工具（演示用，返回模拟数据）。
 *
 * <p>实现 {@code Function<WeatherRequest, String>} 以配合 Spring AI 的
 * {@code FunctionToolCallback.builder(name, function).inputType(WeatherRequest.class)} 构建：
 * 入参 = 模型生成的 JSON 参数（反序列化为 WeatherRequest 记录），出参 = 回喂给模型的工具结果文本。
 *
 * <p><b>为什么入参用 record 而不是教程里的 String？</b>
 * 教程写的是 {@code inputType(String.class)}，但 Spring AI 1.1.0 对 String 入参生成的
 * JSON Schema 是 {@code {"type":"string"}}，不符合 OpenAI 函数调用规范
 * （parameters 必须是 type=object 的结构），硅基流动等 OpenAI 兼容端点拿到非法 schema
 * 后模型无法发起工具调用，表现为"模型返回空内容且无 tool_calls"（已实测踩坑）。
 * 改用 record 后生成 {@code {"type":"object","properties":{...}}} 的规范 schema，问题解决。
 */
public class WeatherQueryTool implements Function<WeatherQueryTool.WeatherRequest, String> {

    /**
     * 工具入参记录：字段即工具参数。
     * JsonSchemaGenerator 会根据 record 字段自动生成 object 类型的参数 schema。
     */
    public record WeatherRequest(
            @JsonPropertyDescription("城市名称，目前支持：北京、上海")
            String city) {
    }

    /**
     * @param request 模型传来的工具参数（Spring AI 已把 JSON 反序列化为 WeatherRequest）
     * @return 模拟的天气数据文本（作为 Observation 回喂给模型）
     */
    @Override
    public String apply(WeatherRequest request) {
        String city = request == null || request.city() == null ? "未知城市" : request.city();

        // 模拟数据：真实场景应调用天气 API，这里固定返回以便稳定演示 ReAct 多轮循环
        if (city.contains("北京")) {
            return """
                    北京今日天气：晴转多云，最高气温 12℃，最低气温 2℃，西北风 4-5 级，空气湿度 35%。
                    未来七天趋势：前三天以晴为主，气温 2~13℃；第四天起有一次弱冷空气过境，多云转阴，
                    气温回落至 -1~8℃；周末天气转好，晴，气温 0~10℃。整体降水概率低，风力偏大，注意防风保暖。""";
        } else if (city.contains("上海")) {
            return """
                    上海今日天气：小雨，最高气温 16℃，最低气温 11℃，东南风 3 级，空气湿度 78%。
                    未来七天趋势：未来两天持续小雨或阵雨，气温 12~17℃；第三天雨止转阴到多云，
                    气温 10~15℃；后半周以多云为主，气温 9~16℃，体感湿冷。""";
        } else {
            return "暂不支持查询「" + city + "」的天气，目前仅支持北京、上海。";
        }
    }

}
