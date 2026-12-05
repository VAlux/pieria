package dev.alvo.pieria.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The document endpoints end to end over the real service, store and readers (the worker is off). */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class DocumentApiTests {
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @Test
  void uploadListGetOriginalAndDelete() throws Exception {
    String profile = "docs-" + UUID.randomUUID();
    byte[] bytes = "# Notes\nAna leads the zanzibar team.\n".getBytes(StandardCharsets.UTF_8);
    String base = "/v1/profiles/" + profile + "/documents";
    // The profile must exist; remembering something creates it.
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/profiles/" + profile + "/memories")
        .contentType("application/json").content("{\"type\":\"fact\",\"content\":\"seed\"}"))
      .andExpect(status().isCreated());

    String added = mvc.perform(multipart(base).file(new MockMultipartFile("file", "notes.md", "text/markdown", bytes)))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$[0].status", is("added")))
      .andExpect(jsonPath("$[0].fileName", is("notes.md")))
      .andReturn().getResponse().getContentAsString();
    String id = json.readTree(added).get(0).get("documentId").asText();

    mvc.perform(multipart(base).file(new MockMultipartFile("file", "notes.md", "text/markdown", bytes)))
      .andExpect(status().isAccepted())
      .andExpect(jsonPath("$[0].status", is("duplicate")))
      .andExpect(jsonPath("$[0].documentId", is(id)));

    mvc.perform(get(base))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.total", is(1)))
      .andExpect(jsonPath("$.items[0].id", is(id)))
      .andExpect(jsonPath("$.items[0].fileName", is("notes.md")));

    mvc.perform(get(base + "/" + id))
      .andExpect(status().isOk())
      .andExpect(jsonPath("$.document.fileName", is("notes.md")));

    mvc.perform(get(base + "/" + id + "/original"))
      .andExpect(status().isOk())
      .andExpect(header().string("X-Content-Type-Options", "nosniff"))
      .andExpect(content().bytes(bytes));

    mvc.perform(delete(base + "/" + id)).andExpect(status().isNoContent());
    mvc.perform(get(base + "/" + id)).andExpect(status().isNotFound());
    mvc.perform(get(base)).andExpect(jsonPath("$.total", is(0)));
  }

  @Test
  void uploadToAnUnknownProfileIs404() throws Exception {
    mvc.perform(multipart("/v1/profiles/nobody-" + UUID.randomUUID() + "/documents")
        .file(new MockMultipartFile("file", "a.md", "text/markdown", new byte[] {'x'})))
      .andExpect(status().isNotFound());
  }

  @Test
  void textBodyWithoutOwnIsAcceptedAndOutside() throws Exception {
    String profile = "docs-" + UUID.randomUUID();
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/profiles/" + profile + "/memories")
        .contentType("application/json").content("{\"type\":\"fact\",\"content\":\"seed\"}"))
      .andExpect(status().isCreated());

    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/v1/profiles/" + profile + "/documents/text")
        .contentType("application/json").content("{\"text\":\"hi there\"}"))
      .andExpect(status().isAccepted());
    mvc.perform(get("/v1/profiles/" + profile + "/documents"))
      .andExpect(jsonPath("$.items[0].trust", is("outside")));
  }
}
