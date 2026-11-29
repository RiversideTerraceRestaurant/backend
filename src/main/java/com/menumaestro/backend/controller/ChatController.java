package com.menumaestro.backend.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.menumaestro.backend.dto.MenuSchemas;
import com.menumaestro.backend.security.ClientIp;
import com.menumaestro.backend.security.RateLimiter;
import com.menumaestro.backend.service.chat.ChatService;
import com.menumaestro.backend.util.RequestBodies;
import com.menumaestro.backend.util.Responses;

import jakarta.servlet.http.HttpServletRequest;

import tools.jackson.databind.node.ObjectNode;

/** POST /api/chat: RTR AI (menu recommendations, restaurant facts and how to book a table). */
@RestController
public class ChatController {
  private final ChatService chat;
  private final RateLimiter limiter;
  private final ClientIp clientIp;

  public ChatController(ChatService chat, RateLimiter limiter, ClientIp clientIp) {
    this.chat = chat;
    this.limiter = limiter;
    this.clientIp = clientIp;
  }

  @PostMapping("/api/chat")
  public ResponseEntity<String> chat(HttpServletRequest request) {
    String ip = clientIp.of(request);
    limiter.limit("chat:" + ip, 10);
    limiter.limit("chat-hour:" + ip, 40, 3600000);
    ObjectNode input = (ObjectNode) MenuSchemas.CHAT.parse(RequestBodies.json(request));
    return Responses.ok(chat.answer(input));
  }
}
