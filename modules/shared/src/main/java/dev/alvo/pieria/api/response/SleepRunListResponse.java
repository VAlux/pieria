package dev.alvo.pieria.api.response;

import java.util.List;

/** A profile's sleep history, newest run first. */
public record SleepRunListResponse(List<SleepRunResponse> runs) {
}
