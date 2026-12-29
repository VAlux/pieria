package dev.alvo.pieria.evaluation.context;

import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

/** Renders a report as one page without external assets. */
final class ContextHtml {
  private ContextHtml() {
  }

  static String render(ContextReport report) {
    ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
    resolver.setPrefix("templates/");
    resolver.setSuffix(".html");
    resolver.setTemplateMode(TemplateMode.HTML);
    resolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
    TemplateEngine engine = new TemplateEngine();
    engine.setTemplateResolver(resolver);

    Map<String, ContextReport.CaseChange> changes = report.comparison() == null ? Map.of()
      : report.comparison().cases().stream().collect(Collectors.toMap(ContextReport.CaseChange::key, change -> change));
    Context context = new Context();
    context.setVariable("report", report);
    context.setVariable("changes", changes);
    return engine.process("context-report", context);
  }
}
