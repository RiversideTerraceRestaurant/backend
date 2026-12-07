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

  /** One row of a list message (title ≤ 24 characters, description ≤ 72) or one reply button (title ≤ 20). */
  public record Choice(String id, String title, String description) {}

  /** Interactive list (24-hour window only): a button that opens up to 10 rows to pick one from. */
  public Result sendList(String to, String body, String button, String sectionTitle, java.util.List<Choice> rows) {
    tools.jackson.databind.node.ArrayNode items = Json.arr();
    for (Choice row : rows) {
      ObjectNode item = Json.obj("id", row.id(), "title", row.title());
      if (row.description() != null) item.put("description", row.description());
      items.add(item);
    }
    return post(Json.obj("messaging_product", "whatsapp", "recipient_type", "individual", "to", normalizePhone(to), "type", "interactive",
      "interactive", Json.obj("type", "list", "body", Json.obj("text", body),
        "action", Json.obj("button", button, "sections", Json.arrOf(Json.obj("title", sectionTitle, "rows", items))))));
  }

  /** Interactive message with one URL button (24-hour window only); body ≤ 1024, button text ≤ 20 characters. */
  public Result sendCtaUrl(String to, String body, String button, String url) {
    String text = body.length() > 1024 ? body.substring(0, 1023) + "…" : body;
    return post(Json.obj("messaging_product", "whatsapp", "recipient_type", "individual", "to", normalizePhone(to), "type", "interactive",
      "interactive", Json.obj("type", "cta_url", "body", Json.obj("text", text),
        "action", Json.obj("name", "cta_url", "parameters", Json.obj("display_text", button, "url", url)))));
  }

  /** Interactive reply buttons (24-hour window only), at most three. */
  public Result sendButtons(String to, String body, java.util.List<Choice> buttons) {
    tools.jackson.databind.node.ArrayNode items = Json.arr();
    for (Choice button : buttons) items.add(Json.obj("type", "reply", "reply", Json.obj("id", button.id(), "title", button.title())));
    return post(Json.obj("messaging_product", "whatsapp", "recipient_type", "individual", "to", normalizePhone(to), "type", "interactive",
      "interactive", Json.obj("type", "button", "body", Json.obj("text", body), "action", Json.obj("buttons", items))));
  }

  /** Published WhatsApp Flow with the one-screen rating form (deployment/whatsapp/rtr_rating.flow.json). */
  public static final String RATING_FLOW = "rtr_rating";

  /** Marketing template whose Flow button opens the rating form; reaches guests outside the 24-hour window. */
  public static final String RATING_TEMPLATE = "rtr_rating_request";

  /** Sends an approved template whose first button is a Flow button. */
  public Result sendFlowTemplate(String to, String name, String language) {
    return post(Json.obj("messaging_product", "whatsapp", "to", normalizePhone(to), "type", "template",
      "template", Json.obj("name", name, "language", Json.obj("code", language), "components", Json.arrOf(
        Json.obj("type", "button", "sub_type", "flow", "index", "0", "parameters", Json.arrOf(
          Json.obj("type", "action", "action", Json.obj("flow_token", "rating-" + normalizePhone(to)))))))));
  }

  /** A message whose button opens a published Flow (24-hour window only). */
  public Result sendFlow(String to, String flowName, String body, String cta, boolean draft) {
    return post(Json.obj("messaging_product", "whatsapp", "recipient_type", "individual", "to", normalizePhone(to), "type", "interactive",
      "interactive", Json.obj("type", "flow", "body", Json.obj("text", body),
        "action", Json.obj("name", "flow", "parameters", Json.obj("flow_message_version", "3", "flow_name", flowName, "flow_cta", cta,
          "flow_action", "navigate", "flow_action_payload", Json.obj("screen", "RATE"),
          // Draft flows can be sent for testing before they are published.
          "mode", draft ? "draft" : "published")))));
  }

  /** Authentication template (category AUTHENTICATION, "Copy code" button) that carries booking OTPs. */
  public static final String OTP_TEMPLATE = "rtr_otp";
  public static final String OTP_TEMPLATE_LANGUAGE = "en";

  /**
   * Sends a one-time code. The approved authentication template works for any guest; when it does not
   * exist yet (code 132001) a plain text is tried, which only arrives if the guest wrote within 24 hours.
   */
  public Result sendOtp(String to, String code) {
    Result template = post(Json.obj("messaging_product", "whatsapp", "to", normalizePhone(to), "type", "template",
      "template", Json.obj("name", OTP_TEMPLATE, "language", Json.obj("code", OTP_TEMPLATE_LANGUAGE), "components", Json.arrOf(
        Json.obj("type", "body", "parameters", Json.arrOf(Json.obj("type", "text", "text", code))),
        Json.obj("type", "button", "sub_type", "url", "index", "0", "parameters", Json.arrOf(Json.obj("type", "text", "text", code)))))));
    if (template.ok() || template.error() == null || !template.error().contains("132001")) return template;
    return sendText(to, "Riverside Terrace: your booking code is " + code + ". It expires in 2 minutes.");
  }

  /** Utility template for booking status updates: "Hi {{1}}, an update on your Riverside Terrace booking {{2}}: {{3}}. …". */
  public static final String BOOKING_TEMPLATE = "rtr_booking_update";

  /** Booking status update; falls back to plain text (24-hour window only) until the template exists. */
  public Result sendBookingUpdate(String to, String name, String code, String update) {
    Result template = post(Json.obj("messaging_product", "whatsapp", "to", normalizePhone(to), "type", "template",
      "template", Json.obj("name", BOOKING_TEMPLATE, "language", Json.obj("code", OTP_TEMPLATE_LANGUAGE), "components", Json.arrOf(
        Json.obj("type", "body", "parameters", Json.arrOf(
          Json.obj("type", "text", "text", name), Json.obj("type", "text", "text", code), Json.obj("type", "text", "text", update)))))));
    if (template.ok() || template.error() == null || !template.error().contains("132001")) return template;
    return sendText(to, "Riverside Terrace · booking " + code + "\n" + update);
  }

  /** WhatsApp number in international digits; a local Vietnamese number (0xxxxxxxxx) gets the 84 country code. */
  public static String internationalPhone(String phone) {
    String digits = normalizePhone(phone);
    return digits.startsWith("0") ? "84" + digits.substring(1) : digits;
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
