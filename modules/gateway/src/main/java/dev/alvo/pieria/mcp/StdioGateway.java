package dev.alvo.pieria.mcp;

import dev.alvo.pieria.client.ClientIdentity;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.mapping.ProfileResolver;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;

/** Runs MCP on the host, forwarding calls to the daemon over HTTP. */
public final class StdioGateway {

  private StdioGateway() {
  }

  public static void start(String daemonUrl, String harness, String version, Path cwd,
                           InputStream input, OutputStream output) {
    var client = new ProfileClient(daemonUrl, new ClientIdentity("gateway", harness, "mcp", version));
    var tools = new MemoryTools(client, ProfileResolver.create(cwd).resolve());
    var callbacks = MethodToolCallbackProvider.builder().toolObjects(tools).build().getToolCallbacks();
    var json = JsonMapper.builder().build();
    var mapper = new JacksonMcpJsonMapper(json);
    var transport = new StdioServerTransportProvider(mapper, input, output);

    // The SDK owns the stdio threads and ends the session at EOF.
    McpServer.sync(transport)
      .jsonMapper(mapper)
      .jsonSchemaValidator(new DefaultJsonSchemaValidator(json))
      .serverInfo("pieria", version)
      .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
      .tools(McpToolUtils.toSyncToolSpecifications(callbacks))
      .build();
  }
}
