package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.conversion.AttentionChangeParser;
import dev.alvo.pieria.api.conversion.NowResponseConverter;
import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.importance.AttentionService;
import dev.alvo.pieria.importance.NowService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * The Now screen of a profile and its sub-profiles, and the person's corrections to what it shows.
 */
@RestController
@RequestMapping("/v1/profiles/{name}")
public class NowController {

  private final NowService now;
  private final AttentionService attention;
  private final NowResponseConverter converter;

  public NowController(NowService now, AttentionService attention, NowResponseConverter converter) {
    this.now = now;
    this.attention = attention;
    this.converter = converter;
  }

  /**
   * What matters now in four groups, read at one moment ({@code asOf}, default now). {@code group}
   * limits the answer to one group, which {@code cursor} (from that group's {@code nextCursor}) then
   * pages through, {@code limit} items at a time.
   */
  @GetMapping("/now")
  public NowResponse now(@PathVariable String name,
                         @RequestParam(name = "asOf", required = false) String asOf,
                         @RequestParam(name = "group", required = false) Integer group,
                         @RequestParam(name = "limit", defaultValue = "20") int limit,
                         @RequestParam(name = "cursor", required = false) String cursor,
                         @RequestParam(name = "includeDismissed", defaultValue = "false") boolean includeDismissed) {
    return converter.convert(now.now(name, asOf, group, limit, cursor, includeDismissed));
  }

  /**
   * Corrects one memory: {@code importance}, {@code anchor}, {@code pinned} and {@code dismissed}, each
   * optional. A {@code null} importance or anchor goes back to the model's. Returns the memory as the
   * screen now shows it.
   */
  @PutMapping("/memories/{id}/attention")
  public NowResponse.Item correct(@PathVariable String name, @PathVariable String id,
                                  @RequestBody JsonNode body) {
    return converter.item(attention.correct(name, id, AttentionChangeParser.parse(body)));
  }
}
