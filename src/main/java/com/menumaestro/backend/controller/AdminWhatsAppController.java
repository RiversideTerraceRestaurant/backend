package com.menumaestro.backend.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.scheduler.RatingRequestJob;
import com.menumaestro.backend.service.WhatsAppService;
import com.menumaestro.backend.util.Json;
import com.menumaestro.backend.util.RequestBodies;
import com.menumaestro.backend.util.Responses;
import com.menumaestro.backend.validation.Schema;
import com.menumaestro.backend.validation.Z;

import jakarta.servlet.http.HttpServletRequest;

import tools.jackson.databind.JsonNode;

/** Admin-only WhatsApp test console (/wa/test): settings status, activity log, simulated and manual messages. */
@RestController
@RequestMapping("/api/admin/wa")
public class AdminWhatsAppController {
  private static final String PHONE = "^\\+?[0-9][0-9 ()-]{6,24}$";
  static final Schema SIMULATE = Z.object()
    .field("from", Z.string().trim().regex(PHONE, "Enter a phone number with country code, e.g. 84901234567."))
    .field("text", Z.string().trim().min(1).max(1000))
    .field("send", Z.bool().withDefault(() -> Json.node(false)));
  static final Schema SEND = Z.object()
    .field("to", Z.string().trim().regex(PHONE, "Enter a phone number with country code, e.g. 84901234567."))
    .field("text", Z.string().trim().max(WhatsAppClient.MAX_TEXT).optional())
    .field("template", Z.string().trim().regex("^[a-z0-9_]{1,512}$", "Template names use lowercase letters, digits and _.").optional())
    .field("language", Z.string().trim().regex("^[a-z]{2,3}(_[A-Z]{2})?$", "Use a template language code such as en_US.").optional());

  static final Schema RATING = Z.object()
    .field("to", Z.string().trim().regex(PHONE, "Enter a phone number with country code, e.g. 84901234567."))
    .field("language", Z.enumOf("en").withDefault(() -> Json.node("en")))
    .field("form", Z.bool().withDefault(() -> Json.node(false)))
    .field("draft", Z.bool().withDefault(() -> Json.node(false)));

  private final WhatsAppService whatsapp;
  private final RatingRequestJob ratingRequests;
  private final String siteUrl;

  public AdminWhatsAppController(WhatsAppService whatsapp, RatingRequestJob ratingRequests, AppConfig config) {
    this.whatsapp = whatsapp;
    this.ratingRequests = ratingRequests;
    this.siteUrl = config.siteUrl();
  }

  @GetMapping("/status")
  public ResponseEntity<String> status() {
    AppConfig.WhatsApp account = whatsapp.account();
    String phoneId = account.phoneNumberId();
    return Responses.ok(Json.obj(
      "canSend", account.canSend(), "canReceive", account.canReceive(), "autoReply", account.autoReply(),
      "accessToken", !account.accessToken().isEmpty(), "phoneNumberId", phoneId.isEmpty() ? null : phoneId,
      "verifyToken", !account.verifyToken().isEmpty(), "appSecret", !account.appSecret().isEmpty(),
      "graphVersion", account.graphVersion(), "webhookUrl", siteUrl + "/api/wa/webhook"));
  }

  @GetMapping("/messages")
  public ResponseEntity<String> messages() { return Responses.ok(Json.obj("events", whatsapp.events())); }

  @DeleteMapping("/messages")
  public ResponseEntity<String> clear() {
    whatsapp.clear();
    return Responses.ok(Json.obj("ok", true));
  }

  /** Runs a guest message through RTR AI as if it came from `from`; `send` also delivers the reply on WhatsApp. */
  @PostMapping("/simulate")
  public ResponseEntity<String> simulate(HttpServletRequest request) {
    JsonNode input = SIMULATE.parse(RequestBodies.json(request));
    String from = WhatsAppClient.normalizePhone(Json.str(input, "from"));
    return Responses.ok(whatsapp.handle(from, null, Json.str(input, "text"), true, Json.bool(input, "send")));
  }

  /** Sends the 1–5 star rating list; the guest's taps are handled by the webhook. */
  @PostMapping("/rating")
  public ResponseEntity<String> rating(HttpServletRequest request) {
    JsonNode input = RATING.parse(RequestBodies.json(request));
    String to = WhatsAppClient.normalizePhone(Json.str(input, "to"));
    WhatsAppClient.Result result = Json.bool(input, "form") ? whatsapp.askRatingForm(to, Json.bool(input, "draft")) : whatsapp.askRating(to, Json.str(input, "language"));
    return Responses.status(result.ok() ? 200 : 502, result.toJson());
  }

  /** Runs the 22:00 rating requests now for today (or ?date=YYYY-MM-DD); bookings already asked are skipped. */
  @PostMapping("/rating/run")
  public ResponseEntity<String> runRatingRequests(HttpServletRequest request) {
    String date = request.getParameter("date");
    if (date != null && !date.matches("^\\d{4}-\\d{2}-\\d{2}$")) throw new ApiException(400, "Use a date such as 2026-12-06.");
    RatingRequestJob.Result result = ratingRequests.run(date);
    return Responses.ok(Json.obj("date", result.date(), "bookings", result.bookings(), "sent", result.sent(), "failed", result.failed()));
  }

  /** Sends a text (only within 24 hours of the guest's last message) or a template such as hello_world. */
  @PostMapping("/send")
  public ResponseEntity<String> send(HttpServletRequest request) {
    JsonNode input = SEND.parse(RequestBodies.json(request));
    String to = WhatsAppClient.normalizePhone(Json.str(input, "to"));
    String template = Json.str(input, "template");
    String text = Json.str(input, "text");
    WhatsAppClient.Result result;
    if (template != null && !template.isEmpty()) result = whatsapp.sendTemplate(to, template, Json.str(input, "language", "en_US"));
    else if (text != null && !text.isEmpty()) result = whatsapp.send(to, text);
    else throw new ApiException(400, "Enter a message or a template name.");
    return Responses.status(result.ok() ? 200 : 502, result.toJson());
  }
}
