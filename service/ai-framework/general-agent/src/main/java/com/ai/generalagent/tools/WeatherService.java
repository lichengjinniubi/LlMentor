package com.ai.generalagent.tools;

import lombok.extern.slf4j.Slf4j;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

/**
 * 天气查询演示工具（对应教程《实战三：手搓 PlanExecuteAgent》效果演示的 WeatherService）。
 *
 * <p>与模块里既有的 {@link WeatherQueryTool}（Function + FunctionToolCallback 风格）
 * 不同，本工具按教程原版写法使用 @Tool 注解 + ToolCallbacks.from 构建，
 * 两者的 mock 数据也刻意保持一致，方便把运行结果与教程日志逐段对比。
 *
 * <p>注意：@Tool 注解由 Spring AI 的 MethodToolCallback 处理，会根据方法参数
 * 自动生成合法的 object 类型参数 schema，不存在 FunctionToolCallback.inputType(String.class)
 * 生成 {"type":"string"} 非法 schema 的坑。
 */
@Service
@Slf4j
public class WeatherService {

    @Tool(description = "根据城市名称查询天气信息", returnDirect = true)
    public String getWeather(@ToolParam(description = "城市名称") String city) {
        log.info("####Tool####: getWeather: {}", city);
        if (city == null) {
            return "请提供城市名称";
        }
        return switch (city) {
            case "北京" -> "北京: 晴, 5°C";
            case "上海" -> "上海: 多云, 12°C";
            case "深圳" -> "深圳: 小雨, 28°C";
            default -> city + ": 下雪, -20°C";
        };
    }
}
