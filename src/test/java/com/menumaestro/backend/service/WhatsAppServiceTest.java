package com.menumaestro.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.menumaestro.backend.client.WhatsAppClient;
import com.menumaestro.backend.config.AppConfig;
import com.menumaestro.backend.security.RateLimiter;
import com.menumaestro.backend.util.Json;

class WhatsAppServiceTest {
  private static AppConfig config(Map<String, String> extra) {
    return AppConfig.load(key -> switch (key) {
      case "SUPABASE_URL" -> "https://example.supabase.co";
      case "SUPABASE_ANON_KEY" -> "public-key";
      case "PUBLIC_SITE_URL" -> "https://rtr.example/";
      default -> extra.get(key);
    });
  }

  @Test
  void whatsappSettingsComeFromTheEnvironment() {
    AppConfig.WhatsApp empty = config(Map.of()).whatsapp();
    assertFalse(empty.canSend());
    assertFalse(empty.canReceive());
    assertTrue(empty.autoReply());
    assertEquals("v23.0", empty.graphVersion());
    AppConfig.WhatsApp full = config(Map.of("WA_ACCESS_TOKEN", "token", "WA_PHONE_NUMBER_ID", "123", "WA_VERIFY_TOKEN", "verify",
      "WA_APP_SECRET", "secret", "WA_AUTO_REPLY", "false")).whatsapp();
    assertTrue(full.canSend());
    assertTrue(full.canReceive());
    assertFalse(full.autoReply());
  }

  @Test
  void webhookSignaturesAreCheckedWithTheAppSecret() throws Exception {
    WhatsAppClient client = new WhatsAppClient(config(Map.of("WA_APP_SECRET", "secret")));
    byte[] body = "{\"object\":\"whatsapp_business_account\"}".getBytes(StandardCharsets.UTF_8);
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec("secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    String signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    assertTrue(client.validSignature(body, signature));
    assertFalse(client.validSignature("{}".getBytes(StandardCharsets.UTF_8), signature));
    assertFalse(client.validSignature(body, "sha256=zz"));
    assertFalse(client.validSignature(body, null));
    assertFalse(new WhatsAppClient(config(Map.of())).validSignature(body, signature));
    assertEquals("84901234567", WhatsAppClient.normalizePhone("+84 90-123 (4567)"));
  }

  @Test
  void answersBecomePlainWhatsAppText() {
    AppConfig config = config(Map.of());
    WhatsAppService service = new WhatsAppService(null, new WhatsAppClient(config), new RateLimiter(), config, new RatingService(null, null, null));
    String menu = service.format(Json.obj("reply", "## Gợi ý\nThử **Margherita** nhé.", "mode", "ai",
      "items", List.of(Json.obj("name", "MARGHERITA ", "price_with_vat", 165000))));
    assertEquals("Gợi ý\nThử *Margherita* nhé.\n\n• MARGHERITA – 165.000đ\n\nhttps://rtr.example/menu", menu);
    String booking = service.format(Json.obj("reply", "Đặt bàn online nhé.", "items", List.of(), "mode", "booking",
      "booking", Json.obj("kind", "online", "query", Json.obj("date", "2026-12-05", "guests", 4))));
    assertEquals("Đặt bàn online nhé.\n\nhttps://rtr.example/booking?date=2026-12-05&guests=4", booking);
  }
}
