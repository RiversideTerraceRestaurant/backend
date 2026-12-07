package com.menumaestro.backend.service.chat;

import java.util.List;
import java.util.regex.Pattern;

import com.menumaestro.backend.util.Js;
import com.menumaestro.backend.util.Json;

import tools.jackson.databind.node.ObjectNode;

/** Recognises "where are you / what is the address" questions so the reply can carry a Google Maps button. */
public final class LocationAssistant {
  private LocationAssistant() {}

  public static final String ADDRESS = "493 Trần Hưng Đạo, An Hải, Đà Nẵng, Việt Nam";
  public static final String MAPS_URL = "https://www.google.com/maps/search/?api=1&query=Riverside+Terrace+Restaurant+493+Tran+Hung+Dao+Da+Nang";

  // Matched against the lower-case, accent-free text (BookingAssistant.normalize).
  private static final List<Pattern> ADDRESS_WORDS = List.of(
    Js.re("\\bdia chi\\b"), Js.re("\\b(o|nam o|cho|duong)\\s*(dau|nao)\\b"), Js.re("\\bchi duong\\b"), Js.re("\\bduong (di|den|toi)\\b"),
    Js.re("\\bban do\\b"), Js.re("\\bvi tri\\b"), Js.re("\\bdinh vi\\b"),
    Js.re("\\baddress\\b"), Js.re("\\bdirections?\\b"), Js.re("\\blocat(ed|ion)\\b"), Js.re("\\b(google )?maps?\\b"),
    Js.re("\\bwhere\\b[^?.!]*\\b(you|restaurant|riverside|it|located|find)\\b"), Js.re("\\bhow (do i|can i|to) (get|go|come)\\b"),
    Js.re("주소|위치|어디\\s*(에|야|예요|있|인가)|찾아가"), Js.re("住所|場所|どこ|行き方|アクセス"), Js.re("地址|在哪|位置|怎么去|怎么走"),
    Js.re("адрес|где\\s+(вы|ресторан|наход)|как (добраться|доехать|пройти)"), Js.re("мекенжай|қайда"),
    Js.re("\\bdireccion\\b|\\bubicacion\\b|\\bdonde (esta|estan|queda|se encuentra)"), Js.re("\\badresse\\b|\\bou (se trouve|etes|est le restaurant)|\\bitineraire\\b"),
    Js.re("\\bindirizzo\\b|\\bdove (si trova|siete|e il|vi trovate)|\\bposizione\\b"),
    Js.re("ที่อยู่|อยู่ที่ไหน|อยู่ตรงไหน|แผนที่|ไปยังไง"), Js.re("\\balamat\\b|\\blokasi\\b|\\bdi ?mana\\b"));

  public static boolean isAddressQuestion(String text) {
    if (text == null || text.isBlank()) return false;
    // Accent-free for Latin scripts; the raw text too, because NFD splits Korean syllables into jamo.
    String normalized = BookingAssistant.normalize(text);
    String lower = Js.lower(text);
    return ADDRESS_WORDS.stream().anyMatch(pattern -> pattern.matcher(normalized).find() || pattern.matcher(lower).find());
  }

  /** The card the web chat shows and the WhatsApp button points to. */
  public static ObjectNode location() { return Json.obj("address", ADDRESS, "mapsUrl", MAPS_URL); }
}
