package com.menumaestro.backend.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.menumaestro.backend.service.chat.BookingAssistant;
import com.menumaestro.backend.service.chat.LocationAssistant;
import com.menumaestro.backend.util.Js;

/**
 * Fixed WhatsApp auto-replies, kept apart from the website assistant: only opening hours, the
 * address and the menu link. No language model and no guest or booking data are involved, so a
 * message cannot talk the bot into anything; everything else (bookings included) gets no reply and
 * is left unread for the team.
 */
public final class WhatsAppReplies {
  private WhatsAppReplies() {}

  public static final String HOURS = "12:00–23:00";
  /** Longer messages are usually real requests or complaints: the team answers those. */
  static final int MAX_LENGTH = 160;

  /** text, plus an optional URL button (button label and url both null for text only). */
  public record Reply(String text, String button, String url) {}

  private record Copy(String hours, String address, String menu, String mapsButton, String menuButton) {}

  private static final Map<String, Copy> COPY = Map.of(
    "en", new Copy("🕛 Riverside Terrace is open from " + HOURS + ".", "📍 Address: 493 Tran Hung Dao, An Hai, Da Nang, Vietnam.", "📖 Menu: ", "Open Google Maps", "View menu"),
    "vi", new Copy("🕛 Riverside Terrace mở cửa từ " + HOURS + ".", "📍 Địa chỉ: " + LocationAssistant.ADDRESS + ".", "📖 Thực đơn: ", "Mở Google Maps", "Xem thực đơn"),
    "ko", new Copy("🕛 Riverside Terrace 영업시간: " + HOURS + ".", "📍 주소: 493 Tran Hung Dao, An Hai, Da Nang, Vietnam.", "📖 메뉴: ", "Google 지도 열기", "메뉴 보기"),
    "ja", new Copy("🕛 Riverside Terrace の営業時間は " + HOURS + " です。", "📍 住所: 493 Tran Hung Dao, An Hai, Da Nang, Vietnam.", "📖 メニュー: ", "Googleマップを開く", "メニューを見る"),
    "cn", new Copy("🕛 Riverside Terrace 营业时间：" + HOURS + "。", "📍 地址：493 Tran Hung Dao, An Hai, Da Nang, Vietnam.", "📖 菜单：", "打开 Google 地图", "查看菜单"),
    "ru", new Copy("🕛 Riverside Terrace открыт с 12:00 до 23:00.", "📍 Адрес: 493 Tran Hung Dao, An Hai, Da Nang, Vietnam.", "📖 Меню: ", "Открыть Google Карты", "Открыть меню"));

  // Matched against the accent-free text and the raw lower-case text (NFD splits Korean syllables).
  private static final List<Pattern> HOURS_WORDS = List.of(
    Js.re("\\b(mo|dong) cua\\b|\\bgio (mo|dong|hoat dong|lam viec)\\b|\\bmay gio\\b"),
    Js.re("\\b(open|opening|close|closing|closed)\\b|\\bhours\\b|\\bwhat time\\b"),
    Js.re("영업\\s*시간|몇\\s*시|문\\s*(열|닫)|오픈"), Js.re("営業時間|何時|開店|閉店"), Js.re("营业时间|營業時間|几点|開門|开门|关门"),
    Js.re("часы работы|режим работы|во сколько|открыт|закрыва"), Js.re("\\bhorario|\\babre\\b|\\bcierra\\b|\\bhoraires?\\b|\\bouvert|\\bferme\\b|\\borari\\b|\\baperto\\b|\\bchiude\\b"),
    Js.re("เปิด|ปิด|กี่โมง"), Js.re("\\bjam (buka|operasi)\\b|\\bbuka\\b|\\btutup\\b"));
  private static final List<Pattern> MENU_WORDS = List.of(
    Js.re("\\bmenu\\b|\\bthuc don\\b|\\bmon an\\b|\\bdo an\\b|\\bdo uong\\b|\\bbang gia\\b"),
    Js.re("\\bfood\\b|\\bdrinks?\\b|\\bdishes\\b|\\bprices?\\b|\\bcarta\\b|\\bcarte\\b"),
    Js.re("메뉴|メニュー|菜单|菜單|меню|เมนู"));

  private static boolean matches(List<Pattern> patterns, String normalized, String lower) {
    return patterns.stream().anyMatch(pattern -> pattern.matcher(normalized).find() || pattern.matcher(lower).find());
  }

  /** The fixed reply for a guest message, or null when the team should answer (no reply is sent). */
  public static Reply answer(String message, String language, String siteUrl) {
    String text = message == null ? "" : Js.trim(message);
    if (text.isEmpty() || text.length() > MAX_LENGTH || BookingAssistant.isBookingQuestion(text)) return null;
    String normalized = BookingAssistant.normalize(text);
    String lower = Js.lower(text);
    boolean hours = matches(HOURS_WORDS, normalized, lower);
    boolean address = LocationAssistant.isAddressQuestion(text);
    boolean menu = matches(MENU_WORDS, normalized, lower);
    if (!hours && !address && !menu) return null;
    Copy copy = COPY.getOrDefault(language, COPY.get("en"));
    String menuUrl = siteUrl + "/menu";
    List<String> lines = new ArrayList<>();
    if (hours) lines.add(copy.hours());
    if (address) lines.add(copy.address());
    if (menu) lines.add(copy.menu() + menuUrl);
    String body = String.join("\n", lines);
    if (address) return new Reply(body, copy.mapsButton(), LocationAssistant.MAPS_URL);
    if (menu) return new Reply(body, copy.menuButton(), menuUrl);
    return new Reply(body, null, null);
  }
}
