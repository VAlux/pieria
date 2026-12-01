package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.SleepRunResponse;
import dev.alvo.pieria.domain.sleep.SleepRun;
import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Maps a stored {@link SleepRun} to its wire shape. The run's result is kept as JSON text in the
 * store and goes out as a JSON object.
 */
@Component
public final class SleepRunResponseConverter implements Converter<SleepRun, SleepRunResponse> {
  private final ObjectMapper mapper;

  public SleepRunResponseConverter(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  @Override
  public SleepRunResponse convert(SleepRun run) {
    return new SleepRunResponse(run.id(), run.trigger().wire(), run.taskId(), run.startedAt(), run.finishedAt(),
      run.state(), run.limitApplied(), run.memoriesSlept(), run.wokeEarly(), run.stages(),
      run.result() == null ? null : mapper.readTree(run.result()), run.error());
  }
}
