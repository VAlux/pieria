package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.importance.AttentionService;
import dev.alvo.pieria.importance.NowView;
import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;

/** Maps the daemon's {@link NowView} onto the wire {@link NowResponse}. */
@Component
public final class NowResponseConverter implements Converter<NowView, NowResponse> {

  @Override
  public NowResponse convert(NowView view) {
    return new NowResponse(view.asOf().toString(), view.multiSpace(), view.waiting(), view.failed(),
      view.groups().stream()
        .map(group -> new NowResponse.Group(group.group(), group.title(), group.count(),
          group.items().stream().map(this::item).toList(), group.nextCursor()))
        .toList());
  }

  /** One item, as the screen and the correction endpoint both show it. */
  public NowResponse.Item item(NowView.ItemView item) {
    return new NowResponse.Item(item.memoryId(), item.content(), item.type(), item.profile(), item.sourceLabel(),
      item.importance().wire(), item.importanceSetBy(), AttentionService.anchorView(item.anchor(), item.anchorSetBy()),
      item.urgency(), item.urgent(), item.days(), item.reason(), item.pinned(), item.dismissed(),
      item.statedOn() == null ? null : item.statedOn().toString(), item.citation(), item.generatedBy(),
      item.disputed() ? true : null);
  }
}
