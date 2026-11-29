package com.menumaestro.backend.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.menumaestro.backend.client.supabase.SupabaseHttp;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Minimal WhatsApp Cloud API client: text and template messages, and webhook signature checks. */
@Component
public class WhatsAppClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(20);
  /** WhatsApp rejects text bodies longer than 4096 characters. */
  public static final int MAX_TEXT = 4096;

  /** Outcome of one send: the WhatsApp message ID when accepted, otherwise the API's error text. */
  public record Result(boolean ok, int status, String messageId, String error) {
    public ObjectNode toJson() { return Json.obj("ok", ok, "status", status, "messageId", messageId, "error", error); }
  }

  private final AppConfig.WhatsApp account;

  @Autowired
  public WhatsAppClient(AppConfig config) { this.account = config.whatsapp(); }

  public WhatsAppClient(AppConfig.WhatsApp account) { this.account = account; }

  public AppConfig.WhatsApp account() { return account; }

  /** Digits only, as the Cloud API expects (no +, spaces or dashes). */
  public static String normalizePhone(String phone) { return phone == null ? "" : phone.replaceAll("\\D", ""); }

  public Result sendText(String to, String body) {
    String text = body.length() > MAX_TEXT ? body.substring(0, MAX_TEXT - 1) + "…" : body;
    return post(Json.obj("messaging_product", "whatsapp", "recipient_type", "individual", "to", normalizePhone(to),
      "type", "text", "text", Json.obj("preview_url", true, "body", text)));
  }

  /** Templates are the only messages allowed outside the 24-hour window after the guest last wrote (e.g. hello_world). */
  public Result sendTemplate(String to, String name, String language) {
    return post(Json.obj("messaging_product", "whatsapp", "to", normalizePhone(to), "type", "template",
      "template", Json.obj("name", name, "language", Json.obj("code", language))));
  }

  private Result post(ObjectNode payload) {
    if (!account.canSend()) return new Result(false, 503, null, "WhatsApp sending is not configured (WA_ACCESS_TOKEN, WA_PHONE_NUMBER_ID).");
    String url = "https://graph.facebook.com/" + account.graphVersion() + "/" + account.phoneNumberId() + "/messages";
    try {
      SupabaseHttp.Response response = SupabaseHttp.send("POST", url,
        Map.of("Authorization", "Bearer " + account.accessToken(), "Content-Type", "application/json"),
        Json.stringify(payload).getBytes(StandardCharsets.UTF_8), TIMEOUT);
      JsonNode body = parse(response.body());
      if (response.status() >= 200 && response.status() < 300) {
        JsonNode messages = Json.get(body, "messages");
        String id = messages != null && messages.isArray() && !messages.isEmpty() ? Json.str(messages.get(0), "id") : null;
        return new Result(true, response.status(), id, null);
      }
      JsonNode error = Json.get(body, "error");
      String message = error == null ? "HTTP " + response.status() : Json.str(error, "message", "HTTP " + response.status());
      JsonNode code = error == null ? null : Json.get(error, "code");
      return new Result(false, response.status(), null, code == null ? message : message + " (code " + Json.jsString(code) + ")");
    } catch (IOException error) {
      return new Result(false, 502, null, "Cannot reach the WhatsApp API: " + error.getMessage());
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      return new Result(false, 502, null, "Interrupted while calling the WhatsApp API.");
    }
  }

  private static JsonNode parse(byte[] body) {
    try { return Json.parse(new String(body, StandardCharsets.UTF_8)); }
    catch (RuntimeException error) { return Json.obj(); }
  }

  /** Checks Meta's X-Hub-Signature-256 header ("sha256=" + HMAC-SHA256 of the raw body with the app secret). */
  public boolean validSignature(byte[] body, String header) {
    if (account.appSecret().isEmpty() || header == null || !header.startsWith("sha256=")) return false;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(account.appSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      byte[] expected = mac.doFinal(body);
      byte[] given = HexFormat.of().parseHex(header.substring("sha256=".length()).trim().toLowerCase());
      return MessageDigest.isEqual(expected, given);
    } catch (IllegalArgumentException | java.security.GeneralSecurityException error) {
      return false;
    }
  }
}
