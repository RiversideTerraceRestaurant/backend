package com.menumaestro.backend.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.dto.MenuSchemas;
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.security.RateLimiter;
import com.menumaestro.backend.service.chat.BookingAssistant;
import com.menumaestro.backend.service.chat.ChatService;
import com.menumaestro.backend.service.chat.LocationAssistant;
import com.menumaestro.backend.util.Async;
import com.menumaestro.backend.util.Js;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * RTR AI on WhatsApp: guest messages from the Cloud API webhook are answered by the same assistant
 * as the website chat. Conversations and an activity log for /wa/test are kept in memory only
 * (bounded, lost on restart), which is enough for testing the channel.
 */
@Service
public class WhatsAppService {
  private static final Logger log = LoggerFactory.getLogger(WhatsAppService.class);
  private static final int MAX_EVENTS = 200;
  private static final int MAX_THREADS = 300;
  private static final int MAX_SEEN = 1000;
  /** MenuSchemas.CHAT accepts at most 12 messages, the last one from the guest. */
  private static final int HISTORY = 11;

  private static final Map<String, String> UNAVAILABLE = Map.of(
    "en", "Sorry, RTR AI cannot answer right now. Please try again in a moment.",
    "vi", "Xin lỗi, RTR AI tạm thời chưa trả lời được. Bạn thử lại sau ít phút nhé.");
  private static final Map<String, String> TEXT_ONLY = Map.of(
    "en", "Sorry, RTR AI can only read text messages for now.",
    "vi", "Xin lỗi, hiện RTR AI chỉ đọc được tin nhắn dạng chữ.");

  private static final class Conversation {
    final List<ObjectNode> messages = new ArrayList<>();
    String conversationId;
    String name;
  }

  private final ChatService chat;
  private final WhatsAppClient client;
  private final RateLimiter limiter;
  private final String siteUrl;
  private final Deque<ObjectNode> events = new ArrayDeque<>();
  private final LinkedHashMap<String, Conversation> threads = new LinkedHashMap<>();
  private final LinkedHashSet<String> seen = new LinkedHashSet<>();
  /** When each guest last wrote to us (memory only): free-form and interactive messages need the last 24 hours. */
  private final LinkedHashMap<String, Instant> lastInbound = new LinkedHashMap<>();
  private final WhatsAppRating rating;

  public WhatsAppService(ChatService chat, WhatsAppClient client, RateLimiter limiter, AppConfig config, RatingService ratings) {
    this.chat = chat;
    this.client = client;
    this.limiter = limiter;
    this.siteUrl = config.siteUrl();
    this.rating = new WhatsAppRating(client, this::record, ratings::submit);
  }

  public AppConfig.WhatsApp account() { return client.account(); }

  // ---------------- activity log ----------------

  private void record(ObjectNode event) {
    event.put("id", UUID.randomUUID().toString());
    event.put("at", Instant.now().toString());
    synchronized (events) {
      events.addFirst(event);
      while (events.size() > MAX_EVENTS) events.removeLast();
    }
  }

  public ArrayNode events() {
    synchronized (events) {
      ArrayNode list = Json.arr();
      for (ObjectNode event : events) list.add(event);
      return list;
    }
  }

  public void clear() {
    synchronized (events) { events.clear(); }
    synchronized (threads) { threads.clear(); }
  }

  // ---------------- webhook ----------------

  /** Handles one webhook payload; messages are answered in the background so Meta gets its 200 at once. */
  public void receive(JsonNode payload) {
    for (JsonNode entry : Json.list(Json.get(payload, "entry"))) {
      for (JsonNode change : Json.list(Json.get(entry, "changes"))) {
        JsonNode value = Json.get(change, "value");
        Map<String, String> names = new LinkedHashMap<>();
        for (JsonNode contact : Json.list(Json.get(value, "contacts"))) {
          names.put(Json.str(contact, "wa_id", ""), Json.str(Json.get(contact, "profile"), "name"));
        }
        for (JsonNode status : Json.list(Json.get(value, "statuses"))) recordStatus(status);
        for (JsonNode message : Json.list(Json.get(value, "messages"))) {
          String id = Json.str(message, "id");
          if (id != null && !firstTime(id)) continue; // Meta retries deliveries; answer each message once.
          String from = WhatsAppClient.normalizePhone(Json.str(message, "from"));
          wrote(from);
          String type = Json.str(message, "type", "");
          String name = names.get(from);
          if ("text".equals(type)) {
            String text = Json.str(Json.get(message, "text"), "body", "");
            Async.EXECUTOR.submit(() -> {
              if (rating.onText(from, text)) record(Json.obj("direction", "in", "phone", from, "name", name, "text", text, "mode", "rating", "simulated", false));
              else handle(from, name, text, false, account().autoReply());
            });
          } else if ("interactive".equals(type)) {
            // A tap on a list row or reply button (the rating flow).
            JsonNode interactive = Json.get(message, "interactive");
            JsonNode form = Json.get(interactive, "nfm_reply");
            if (form != null) {
              // The rating form (WhatsApp Flow) was submitted.
              String answers = Json.str(form, "response_json", "{}");
              record(Json.obj("direction", "in", "phone", from, "name", name, "text", "[rating form sent]", "mode", "rating", "simulated", false));
              Async.EXECUTOR.submit(() -> {
                try { rating.onForm(from, name, answers); }
                catch (RuntimeException error) { record(Json.obj("direction", "error", "phone", from, "error", "Rating form: " + error.getMessage())); }
              });
              continue;
            }
            JsonNode reply = Json.get(interactive, "list_reply") != null ? Json.get(interactive, "list_reply") : Json.get(interactive, "button_reply");
            String choiceId = Json.str(reply, "id");
            String title = Json.str(reply, "title", "");
            record(Json.obj("direction", "in", "phone", from, "name", name, "text", title, "mode", "rating", "simulated", false));
            Async.EXECUTOR.submit(() -> {
              try { rating.onChoice(from, choiceId, title); }
              catch (RuntimeException error) { record(Json.obj("direction", "error", "phone", from, "error", "Rating flow: " + error.getMessage())); }
            });
          } else {
            record(Json.obj("direction", "in", "phone", from, "name", name, "text", "[" + type + "]", "simulated", false));
            if (account().autoReply()) Async.EXECUTOR.submit(() -> send(from, TEXT_ONLY.get(languageOf(""))));
          }
        }
      }
    }
  }

  private void wrote(String phone) {
    synchronized (lastInbound) {
      lastInbound.remove(phone);
      lastInbound.put(phone, Instant.now());
      if (lastInbound.size() > MAX_SEEN) { Iterator<String> oldest = lastInbound.keySet().iterator(); oldest.next(); oldest.remove(); }
    }
  }

  /** Whether the guest wrote within the last 23 hours (a margin under Meta's 24-hour window). */
  public boolean inWindow(String phone) {
    synchronized (lastInbound) {
      Instant last = lastInbound.get(WhatsAppClient.normalizePhone(phone));
      return last != null && last.isAfter(Instant.now().minusSeconds(23 * 3600));
    }
  }

  /**
   * Asks a guest to rate their visit: the rating form directly inside the 24-hour window, otherwise the
   * approved template with the form button; while that template is missing, the form is tried anyway.
   */
  public WhatsAppClient.Result requestRating(String phone) {
    if (inWindow(phone)) return rating.askWithForm(phone, false);
    WhatsAppClient.Result result = client.sendFlowTemplate(phone, WhatsAppClient.RATING_TEMPLATE, "en");
    record(Json.obj("direction", "out", "phone", phone, "text", "[template " + WhatsAppClient.RATING_TEMPLATE + "]", "mode", "rating",
      "sent", result.ok(), "messageId", result.messageId(), "error", result.error()));
    if (!result.ok() && result.error() != null && result.error().contains("132001")) return rating.askWithForm(phone, false);
    return result;
  }

  private boolean firstTime(String messageId) {
    synchronized (seen) {
      if (!seen.add(messageId)) return false;
      if (seen.size() > MAX_SEEN) { Iterator<String> oldest = seen.iterator(); oldest.next(); oldest.remove(); }
      return true;
    }
  }

  private void recordStatus(JsonNode status) {
    List<String> errors = new ArrayList<>();
    for (JsonNode error : Json.list(Json.get(status, "errors"))) errors.add(Json.str(error, "title", Json.str(error, "message", "error")));
    record(Json.obj("direction", "status", "phone", Json.str(status, "recipient_id"), "status", Json.str(status, "status"),
      "messageId", Json.str(status, "id"), "error", errors.isEmpty() ? null : String.join("; ", errors)));
  }

  // ---------------- conversation ----------------

  private static String languageOf(String text) { return BookingAssistant.detectLanguage(text, "en"); }

  private Conversation thread(String phone) {
    synchronized (threads) {
      Conversation thread = threads.remove(phone);
      if (thread == null) thread = new Conversation();
      threads.put(phone, thread); // most recently used last
      if (threads.size() > MAX_THREADS) { Iterator<String> oldest = threads.keySet().iterator(); oldest.next(); oldest.remove(); }
      return thread;
    }
  }

  /**
   * Answers one guest message with RTR AI and, when `send` is true, delivers the reply on WhatsApp.
   * Simulated messages (from /wa/test) go through exactly the same path.
   */
  public ObjectNode handle(String phone, String name, String text, boolean simulated, boolean send) {
    String body = Js.trim(text == null ? "" : text);
    record(Json.obj("direction", "in", "phone", phone, "name", name, "text", body, "simulated", simulated));
    if (body.isEmpty()) return Json.obj("reply", "", "sent", false);
    String language = languageOf(body);
    try {
      limiter.limit("wa:" + phone, 10);
      limiter.limit("wa-hour:" + phone, 60, 3600000);
    } catch (ApiException error) {
      record(Json.obj("direction", "error", "phone", phone, "error", "Rate limited: " + error.getMessage()));
      return Json.obj("reply", "", "sent", false, "error", error.getMessage());
    }
    Conversation thread = thread(phone);
    String reply;
    String mode;
    boolean withMap = false;
    long started = System.currentTimeMillis();
    synchronized (thread) {
      if (name != null) thread.name = name;
      ArrayNode messages = Json.arr();
      for (ObjectNode message : thread.messages) messages.add(message);
      ObjectNode user = Json.obj("role", "user", "content", Js.slice(body, 1000));
      messages.add(user);
      ObjectNode input = Json.obj("action", "chat", "context", "home", "language", language, "messages", messages);
      if (thread.conversationId != null) input.put("conversationId", thread.conversationId);
      try {
        ObjectNode answer = chat.answer((ObjectNode) MenuSchemas.CHAT.parse(input));
        thread.conversationId = Json.str(answer, "conversationId", thread.conversationId);
        reply = format(answer);
        mode = Json.str(answer, "mode", "ai");
        withMap = answer.has("location");
        thread.messages.add(user);
        thread.messages.add(Json.obj("role", "assistant", "content", Js.slice(reply, 1000)));
        while (thread.messages.size() > HISTORY - 1) thread.messages.remove(0);
      } catch (RuntimeException error) {
        log.warn(Json.stringify(Json.obj("event", "wa.answer_failed", "error", error.getMessage())));
        reply = UNAVAILABLE.getOrDefault(language, UNAVAILABLE.get("en"));
        mode = "unavailable";
      }
    }
    ObjectNode out = Json.obj("direction", "out", "phone", phone, "text", reply, "mode", mode, "simulated", simulated,
      "durationMs", System.currentTimeMillis() - started);
    ObjectNode result = Json.obj("reply", reply, "mode", mode, "sent", false);
    if (send) {
      WhatsAppClient.Result delivery = withMap ? sendWithMap(phone, reply, language) : client.sendText(phone, reply);
      out.put("sent", delivery.ok());
      out.put("messageId", delivery.messageId());
      if (!delivery.ok()) out.put("error", delivery.error());
      result.put("sent", delivery.ok());
      if (!delivery.ok()) result.put("error", delivery.error());
    }
    record(out);
    // No message text or phone number in the server log.
    log.info(Json.stringify(Json.obj("event", "wa.reply", "mode", mode, "simulated", simulated, "send", send,
      "sent", Json.bool(result, "sent"), "error", Json.str(result, "error"), "durationMs", out.get("durationMs"))));
    return result;
  }

  private static final Map<String, String> MAP_BUTTON = Map.ofEntries(Map.entry("en", "Open Google Maps"), Map.entry("vi", "Mở Google Maps"),
    Map.entry("ko", "Google 지도 열기"), Map.entry("ja", "Googleマップを開く"), Map.entry("cn", "打开 Google 地图"), Map.entry("ru", "Открыть Google Карты"),
    Map.entry("kz", "Google Maps ашу"), Map.entry("es", "Abrir Google Maps"), Map.entry("fr", "Ouvrir Google Maps"), Map.entry("it", "Apri Google Maps"),
    Map.entry("th", "เปิด Google Maps"), Map.entry("ms", "Buka Google Maps"), Map.entry("id", "Buka Google Maps"));

  /** Address answers: the reply with a Google Maps button, falling back to text with the link if the button is refused. */
  private WhatsAppClient.Result sendWithMap(String phone, String reply, String language) {
    String body = reply.contains(LocationAssistant.ADDRESS) ? reply : reply + "\n\n📍 " + LocationAssistant.ADDRESS;
    WhatsAppClient.Result result = client.sendCtaUrl(phone, body, MAP_BUTTON.getOrDefault(language, MAP_BUTTON.get("en")), LocationAssistant.MAPS_URL);
    return result.ok() ? result : client.sendText(phone, body + "\n" + LocationAssistant.MAPS_URL);
  }

  /** Sends a message typed on /wa/test (or a fixed notice) without involving the assistant. */
  public WhatsAppClient.Result send(String phone, String text) {
    WhatsAppClient.Result result = client.sendText(phone, text);
    record(Json.obj("direction", "out", "phone", phone, "text", text, "mode", "manual", "sent", result.ok(), "messageId", result.messageId(), "error", result.error()));
    return result;
  }

  /** Asks the guest for a 1–5 star rating (interactive list, so only within 24 hours of their last message). */
  public WhatsAppClient.Result askRating(String phone, String language) { return rating.ask(phone, language); }

  /** Sends the one-screen rating form (WhatsApp Flow `rtr_rating`, must be published). */
  public WhatsAppClient.Result askRatingForm(String phone, boolean draft) { return rating.askWithForm(phone, draft); }

  public WhatsAppClient.Result sendTemplate(String phone, String template, String language) {
    WhatsAppClient.Result result = client.sendTemplate(phone, template, language);
    record(Json.obj("direction", "out", "phone", phone, "text", "[template " + template + " / " + language + "]", "mode", "template",
      "sent", result.ok(), "messageId", result.messageId(), "error", result.error()));
    return result;
  }

  // ---------------- formatting ----------------

  private static String price(long amount) { return String.format("%,d", amount).replace(',', '.') + "đ"; }

  /** Plain WhatsApp text for a chat answer: the reply, the suggested dishes with prices, and any booking link. */
  String format(ObjectNode answer) {
    StringBuilder text = new StringBuilder(markdownToWhatsApp(Json.str(answer, "reply", "")));
    List<JsonNode> items = Json.list(answer.get("items"));
    if (!items.isEmpty()) {
      text.append("\n");
      for (JsonNode item : items) {
        text.append("\n• ").append(Js.trim(Json.jsString(item.get("name"))));
        JsonNode amount = item.get("price_with_vat");
        if (amount != null && amount.isNumber()) text.append(" – ").append(price(amount.asLong()));
      }
      text.append("\n\n").append(siteUrl).append("/menu");
    }
    JsonNode booking = answer.get("booking");
    if (booking != null && booking.isObject()) {
      if ("online".equals(Json.str(booking, "kind"))) {
        List<String> query = new ArrayList<>();
        JsonNode params = booking.get("query");
        if (params != null && params.isObject()) {
          for (Map.Entry<String, JsonNode> param : params.properties()) {
            query.add(param.getKey() + "=" + URLEncoder.encode(Json.jsString(param.getValue()), StandardCharsets.UTF_8));
          }
        }
        text.append("\n\n").append(siteUrl).append("/booking").append(query.isEmpty() ? "" : "?" + String.join("&", query));
      } else {
        text.append("\n\n").append(Json.str(booking, "phoneLabel", "")).append(" · ").append(Json.str(booking, "email", ""));
      }
    }
    return Js.trim(text.toString());
  }

  /** WhatsApp bold is *text*; models sometimes answer with Markdown **text** or headings. */
  static String markdownToWhatsApp(String text) {
    return text.replaceAll("\\*\\*(.+?)\\*\\*", "*$1*").replaceAll("(?m)^#{1,6}\\s*", "");
  }
}
