package com.menumaestro.backend.service;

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
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.security.RateLimiter;
import com.menumaestro.backend.service.chat.BookingAssistant;
import com.menumaestro.backend.util.Async;
import com.menumaestro.backend.util.Js;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * WhatsApp channel: guest messages from the Cloud API webhook get fixed auto-replies (WhatsAppReplies:
 * opening hours, address, menu link) and everything else is left for the team. The activity log for
 * /wa/test is kept in memory only (bounded, lost on restart).
 */
@Service
public class WhatsAppService {
  private static final Logger log = LoggerFactory.getLogger(WhatsAppService.class);
  private static final int MAX_EVENTS = 200;
  private static final int MAX_SEEN = 1000;


  private final WhatsAppClient client;
  private final RateLimiter limiter;
  private final String siteUrl;
  private final Deque<ObjectNode> events = new ArrayDeque<>();
  private final LinkedHashSet<String> seen = new LinkedHashSet<>();
  /** When each guest last wrote to us (memory only): free-form and interactive messages need the last 24 hours. */
  private final LinkedHashMap<String, Instant> lastInbound = new LinkedHashMap<>();
  private final WhatsAppRating rating;
  private final PushService push;

  public WhatsAppService(WhatsAppClient client, RateLimiter limiter, AppConfig config, RatingService ratings, PushService push) {
    this.push = push;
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
            // Photos, voice notes, stickers…: no automatic answer, the team replies from the WhatsApp app.
            notifyTeam(from, name, "[" + type + "]");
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

  /**
   * Answers one guest message with RTR AI and, when `send` is true, delivers the reply on WhatsApp.
   * Simulated messages (from /wa/test) go through exactly the same path.
   */
  public ObjectNode handle(String phone, String name, String text, boolean simulated, boolean send) {
    String body = Js.trim(text == null ? "" : text);
    record(Json.obj("direction", "in", "phone", phone, "name", name, "text", body, "simulated", simulated));
    if (body.isEmpty()) return Json.obj("reply", "", "sent", false);
    WhatsAppReplies.Reply reply = WhatsAppReplies.answer(body, languageOf(body), siteUrl);
    if (reply != null) {
      try {
        limiter.limit("wa:" + phone, 10);
        limiter.limit("wa-hour:" + phone, 60, 3600000);
      } catch (ApiException error) {
        record(Json.obj("direction", "error", "phone", phone, "error", "Rate limited: " + error.getMessage()));
        reply = null;
      }
    }
    if (reply == null) {
      // Anything but hours, address or menu gets no reply at all: the message stays unread in the
      // restaurant's WhatsApp app (nothing marks it read) and the team is pinged to answer by hand.
      record(Json.obj("direction", "out", "phone", phone, "text", "(no reply, left for the team)", "mode", "skipped", "simulated", simulated));
      if (send) notifyTeam(phone, name, body);
      log.info(Json.stringify(Json.obj("event", "wa.reply", "mode", "skipped", "simulated", simulated, "send", send)));
      return Json.obj("reply", "", "mode", "skipped", "skipped", true, "sent", false);
    }
    ObjectNode out = Json.obj("direction", "out", "phone", phone, "text", reply.text(), "mode", "auto", "simulated", simulated);
    ObjectNode result = Json.obj("reply", reply.text(), "mode", "auto", "sent", false);
    if (send) {
      WhatsAppClient.Result delivery = deliver(phone, reply);
      out.put("sent", delivery.ok());
      out.put("messageId", delivery.messageId());
      if (!delivery.ok()) out.put("error", delivery.error());
      result.put("sent", delivery.ok());
      if (!delivery.ok()) result.put("error", delivery.error());
    }
    record(out);
    // No message text or phone number in the server log.
    log.info(Json.stringify(Json.obj("event", "wa.reply", "mode", "auto", "simulated", simulated, "send", send,
      "sent", Json.bool(result, "sent"), "error", Json.str(result, "error"))));
    return result;
  }

  /** The reply with its URL button, falling back to plain text (links included) if the button is refused. */
  private WhatsAppClient.Result deliver(String phone, WhatsAppReplies.Reply reply) {
    if (reply.url() == null) return client.sendText(phone, reply.text());
    WhatsAppClient.Result result = client.sendCtaUrl(phone, reply.text(), reply.button(), reply.url());
    if (result.ok()) return result;
    return client.sendText(phone, reply.text().contains(reply.url()) ? reply.text() : reply.text() + "\n" + reply.url());
  }

  /** Web push to the team's devices for a WhatsApp message the assistant left for them; tapping opens the chat in WhatsApp. */
  private void notifyTeam(String phone, String name, String text) {
    if (push == null || !push.configured()) return;
    Async.EXECUTOR.submit(() -> push.broadcast(Json.obj("title", "💬 WhatsApp · " + (name != null ? name : "+" + phone),
      "body", Js.slice(text, 140), "url", "https://wa.me/" + phone, "tag", "wa-" + phone)));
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
}
