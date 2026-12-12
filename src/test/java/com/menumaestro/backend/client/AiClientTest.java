package com.menumaestro.backend.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.menumaestro.backend.client.supabase.SupabaseHttp;
import com.menumaestro.backend.util.Json;

class AiClientTest {
  private static final String GEMINI = "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent";
  private static final String GROQ_MODELS = "https://api.groq.com/openai/v1/models";
  private static final String GROQ_CHAT = "https://api.groq.com/openai/v1/chat/completions";

  @Test
  void geminiSucceedsWithoutContactingGroq() {
    List<String> calls = new ArrayList<>();
    AiClient client = new AiClient("groq-test", "auto", "gemini-test", null, (method, url, headers, body, timeout) -> {
      calls.add(url);
      assertEquals("gemini-test", headers.get("x-goog-api-key"));
      assertEquals("LOW", Json.parse(new String(body, StandardCharsets.UTF_8)).at("/generationConfig/thinkingConfig/thinkingLevel").stringValue());
      return response(200, Json.stringify(Json.obj("candidates", Json.arrOf(Json.obj("content", Json.obj("parts", Json.arrOf(
        Json.obj("thought", true, "text", "Checking the output"),
        Json.obj("text", "{\"ok\":true}"))))))));
    }, System::currentTimeMillis, ignored -> {}, ignored -> {});

    assertEquals("gemini", client.provider());
    assertTrue(client.json("Respond with JSON.", Json.obj(), Json.obj("type", "object")).path("ok").asBoolean());
    assertEquals(List.of(GEMINI), calls);
  }

  @Test
  void geminiFailureTriggersGroqDiscoveryAndCompletion() {
    List<String> calls = new ArrayList<>();
    AiClient client = new AiClient("groq-test", "auto", "gemini-test", null, (method, url, headers, body, timeout) -> {
      calls.add(url);
      return switch (url) {
        case GEMINI -> response(503, "{}");
        case GROQ_MODELS -> response(200, "{\"data\":[{\"id\":\"llama-3.3-70b-versatile\",\"active\":true}]}");
        case GROQ_CHAT -> response(200, Json.stringify(Json.obj("choices", Json.arrOf(
          Json.obj("message", Json.obj("content", "{\"ok\":true}"))))));
        default -> throw new AssertionError(url);
      };
    }, System::currentTimeMillis, ignored -> {}, ignored -> {});

    assertTrue(client.json("Respond with JSON.", Json.obj(), Json.obj("type", "object")).path("ok").asBoolean());
    assertEquals(List.of(GEMINI, GROQ_MODELS, GROQ_CHAT), calls);
  }

  private static SupabaseHttp.Response response(int status, String body) {
    return new SupabaseHttp.Response(status, body.getBytes(StandardCharsets.UTF_8), Map.of());
  }
}
