package com.hiox.media.asr;

import com.hiox.common.Json;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 智谱 ASR：响应解析（两种协议形态）、multipart 组包可被服务端解析。 */
class ZhiPuAsrProviderTest {

    @Test
    void parsesChatStyleResponse() throws Exception {
        String json = "{\"choices\":[{\"message\":{\"content\":\"HT-2000 续航多少\"}}]}";
        assertEquals("HT-2000 续航多少", ZhiPuAsrProvider.parse(Json.MAPPER.readTree(json)));
    }

    @Test
    void parsesPlainTextResponse() throws Exception {
        assertEquals("今天天气不错", ZhiPuAsrProvider.parse(Json.MAPPER.readTree("{\"text\":\"今天天气不错\"}")));
    }

    @Test
    void emptyTextFallsBackToEmpty() throws Exception {
        assertEquals("", ZhiPuAsrProvider.parse(Json.MAPPER.readTree("{\"text\":\"\"}")));
        assertEquals("", ZhiPuAsrProvider.parse(Json.MAPPER.readTree("{\"choices\":[]}")));
        assertEquals("", ZhiPuAsrProvider.parse(Json.MAPPER.readTree("{}")));
    }

    @Test
    void multipartBodyCarriesModelAndFile() throws Exception {
        byte[] body = MultipartForm.build("BND", List.of(
                MultipartForm.Part.text("model", "glm-asr"),
                MultipartForm.Part.file("file", "audio.wav", "audio/wav", new byte[]{1, 2, 3})));
        String text = new String(body, StandardCharsets.UTF_8);

        assertTrue(text.contains("name=\"model\""));
        assertTrue(text.contains("glm-asr"));
        assertTrue(text.contains("name=\"file\"; filename=\"audio.wav\""));
        assertTrue(text.contains("Content-Type: audio/wav"));
        assertTrue(text.endsWith("--BND--\r\n"));
        assertTrue(text.contains(String.valueOf((char) 1))); // 二进制段原样
    }
}