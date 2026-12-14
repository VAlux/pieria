package dev.alvo.pieria.mcp;

import io.modelcontextprotocol.spec.McpSchema;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;
import org.springframework.ai.tool.annotation.Tool;

/** Registers the SDK's JSON DTOs and the annotated tool methods for the native CLI. */
public final class McpNativeFeature implements Feature {

  @Override
  public void beforeAnalysis(BeforeAnalysisAccess access) {
    RuntimeReflection.register(MemoryTools.class);
    var methods = MemoryTools.class.getDeclaredMethods();
    RuntimeReflection.register(methods);
    for (var method : methods) {
      Tool tool = method.getAnnotation(Tool.class);
      if (tool != null) {
        RuntimeReflection.register(tool.resultConverter().getDeclaredConstructors());
      }
    }
    registerSchema(McpSchema.class);
  }

  private static void registerSchema(Class<?> type) {
    RuntimeReflection.register(type);
    RuntimeReflection.register(type.getDeclaredConstructors());
    RuntimeReflection.register(type.getDeclaredMethods());
    RuntimeReflection.register(type.getDeclaredFields());
    for (Class<?> nested : type.getDeclaredClasses()) {
      registerSchema(nested);
    }
  }
}
