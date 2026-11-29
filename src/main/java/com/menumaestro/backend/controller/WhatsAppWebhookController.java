package com.menumaestro.backend.controller;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.exception.ApiException;
import com.menumaestro.backend.service.WhatsAppService;
import com.menumaestro.backend.util.Json;
import com.menumaestro.backend.util.RequestBodies;
import com.menumaestro.backend.util.Responses;

import jakarta.servlet.http.HttpServletRequest;

import tools.jackson.databind.JsonNode;

/**
 * WhatsApp Cloud API webhook (callback URL https://<site>/api/wa/webhook): the GET subscription
 * handshake and signed POST notifications of guest messages and delivery statuses.
 */
@RestController
@RequestMapping("/api/wa/webhook")
public class WhatsAppWebhookController {
  private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhookController.class);

  private final WhatsAppService whatsapp;
  private final WhatsAppClient client;

  public WhatsAppWebhookController(WhatsAppService whatsapp, WhatsAppClient client) {
    this.whatsapp = whatsapp;
    this.client = client;
  }

  @GetMapping
  public ResponseEntity<String> verify(HttpServletRequest request) {
    String token = whatsapp.account().verifyToken();
    if (!token.isEmpty() && "subscribe".equals(request.getParameter("hub.mode")) && token.equals(request.getParameter("hub.verify_token"))) {
      String challenge = request.getParameter("hub.challenge");
      return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge == null ? "" : challenge);
    }
    throw new ApiException(403, "Webhook verification failed.");
  }

  @PostMapping
  public ResponseEntity<String> receive(HttpServletRequest request) {
    if (!whatsapp.account().canReceive()) throw new ApiException(503, "WhatsApp webhook is not configured.");
    byte[] body = RequestBodies.raw(request, 262144);
    if (!client.validSignature(body, request.getHeader("X-Hub-Signature-256"))) {
      log.warn(Json.stringify(Json.obj("event", "wa.bad_signature")));
      throw new ApiException(401, "Invalid signature.");
    }
    JsonNode payload;
    try { payload = Json.parse(new String(body, StandardCharsets.UTF_8)); }
    catch (RuntimeException error) { throw new ApiException(400, "Invalid JSON."); }
    whatsapp.receive(payload);
    return Responses.ok(Json.obj("ok", true));
  }
}
