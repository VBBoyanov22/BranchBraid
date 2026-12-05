package dev.branchbraid.platform;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class HelperDownloadsTest {
    @Test
    void manifestHashesMatchTheExactSourceAndDownloadBytes() throws Exception {
        var helpers = new HelperDownloads();
        var mvc = MockMvcBuilders.standaloneSetup(helpers, new ProjectSetupController(mock(ProjectSetup.class), helpers)).build();
        var json = new ObjectMapper();
        var manifest = mvc.perform(get("/project-setup")).andExpect(status().isOk()).andReturn().getResponse();
        var project = json.readTree(manifest.getContentAsByteArray()).path("helper");
        assertEquals(HelperDownloads.PROJECT_PATH, project.path("path").asString());
        assertEquals("branchbraid-project-setup.py", project.path("filename").asString());
        assertEquals(helpers.projectHelper().sha256(), project.path("sha256").asString());
        assertDownload(mvc, helpers.projectHelper());
        assertDownload(mvc, helpers.mcpHelper());
        mvc.perform(post(HelperDownloads.PROJECT_PATH)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/v1/project-setup/helpers/other.py")).andExpect(status().isNotFound());
    }

    private static void assertDownload(MockMvc mvc, HelperDownloads.Description helper) throws Exception {
        var response = mvc.perform(get(helper.path())).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "text/plain;charset=UTF-8"))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andReturn().getResponse();
        var disposition = ContentDisposition.parse(response.getHeader(HttpHeaders.CONTENT_DISPOSITION));
        assertEquals("attachment", disposition.getType());
        assertEquals(helper.filename(), disposition.getFilename());
        byte[] source = Files.readAllBytes(Path.of("..", "scripts", helper.filename()));
        assertArrayEquals(source, response.getContentAsByteArray());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source)), helper.sha256());
        mvc.perform(head(helper.path())).andExpect(status().isOk())
            .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, source.length));
    }
}
