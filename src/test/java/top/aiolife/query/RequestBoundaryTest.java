package top.aiolife.query;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RequestBoundaryTest {
    private final QueryService service = mock(QueryService.class);
    private MockMvc mvc;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new QueryController(service))
                .setMessageConverters(new JacksonJsonHttpMessageConverter(JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()))
                .setControllerAdvice(new QueryErrors()).addFilters(new RequestBoundaryFilter()).build();
    }

    @Test void forgedRoleNeverReachesService() throws Exception {
        mvc.perform(get("/api/v1/datasets").header("Authorization", "Bearer aqt_fake").header("X-Hasura-Role", "admin"))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
        verifyNoInteractions(service);
    }

    @Test void oversizedRequestIsRejectedBeforeParsing() throws Exception {
        mvc.perform(post("/api/v1/queries/execute").contentType(MediaType.APPLICATION_JSON).content("x".repeat(65537)))
                .andExpect(status().isContentTooLarge());
        verifyNoInteractions(service);
    }
}
