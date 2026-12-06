package com.menumaestro.backend.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.menumaestro.backend.service.RatingService;
import com.menumaestro.backend.util.Responses;

/** Admin page "Ratings": guest ratings from the WhatsApp form, newest booking date first. */
@RestController
@RequestMapping("/api/admin/ratings")
public class AdminRatingController {
  private final RatingService ratings;

  public AdminRatingController(RatingService ratings) { this.ratings = ratings; }

  @GetMapping
  public ResponseEntity<String> list() { return Responses.ok(ratings.list()); }
}
