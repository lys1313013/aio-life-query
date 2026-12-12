package top.aiolife.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DatasetAccessClientTest {
    private final ObjectMapper json=new ObjectMapper();
    private final BoundedHttp http=mock(BoundedHttp.class);
    private final AccessClient client=new AccessClient(http,new QueryProperties(URI.create("http://auth"),URI.create("http://hasura"),"s".repeat(32),"w".repeat(32),Path.of("unused")));
    private Map<String,Object> decision(String role,String scope) {
        return Map.of("userId","9007199254740993","appId","aio-life-query","role",role,"scopes",List.of(scope),"credentialId","a".repeat(32),"credentialType","login","expiresAt",Long.MAX_VALUE);
    }
    @ParameterizedTest @ValueSource(strings={"exercise_record","read_record","movie","movie_ranking","b_video","event_record"})
    void roleAndScopeMustMatchTheRequestedDataset(String name) {
        var dataset=QueryDatasets.named(name);
        {
            var body=json.createObjectNode().put("code",0);
            body.set("data",json.valueToTree(decision(dataset.role(),dataset.scope())));
            when(http.post(any(),anyMap(),eq(Map.of("dataset",dataset.accessDataset())),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,body));
            assertEquals("9007199254740993",client.evaluate("token",name).userId());
            body.set("data",json.valueToTree(decision("ai_time_reader","time.read")));
            assertThrows(QueryException.class,()->client.evaluate("token",name));
        }
    }
    @Test void overviewUsesOneAuthorizationAndProjectsOnlyGrantedModels() {
        var envelope = json.createObjectNode().put("code", 0);
        var data = json.valueToTree(decision("ai_query_model_overview", "time.read"));
        envelope.set("data", data);
        when(http.post(any(), anyMap(), eq(Map.of("dataset", "model_overview")), anyInt(), anyInt()))
                .thenReturn(new BoundedHttp.Response(200, envelope));
        var store = mock(ExecutionStore.class);
        var audit = mock(QueryAudit.class);
        var service = new QueryService(client, null, store, http, audit, null, json);
        var result = json.valueToTree(service.modelOverview("token"));
        assertEquals(1, result.size());
        assertEquals("time_record", result.at("/0/name").textValue());
        assertEquals("结束分钟", result.at("/0/fields/endMinute").textValue());
        assertEquals("TimeCategory", result.at("/0/relations/category/typeName").textValue());
        assertTrue(result.at("/0/relations/category/fields").isArray());
        assertFalse(result.get(0).has("graphqlSdl"));
        assertFalse(result.get(0).has("queryExample"));
        verify(http).post(any(), anyMap(), eq(Map.of("dataset", "model_overview")), anyInt(), anyInt());
        verifyNoMoreInteractions(http);
        verify(store).rate("9007199254740993");
        verify(audit).write(anyString(), any(), eq("MODEL_OVERVIEW_READ"), isNull(), eq(1), eq("catalog"));

        var scopes = (com.fasterxml.jackson.databind.node.ArrayNode) data.path("scopes");
        scopes.removeAll().add("movie.read");
        var movies = json.valueToTree(service.modelOverview("token"));
        assertEquals(2, movies.size());
        assertEquals("movie", movies.at("/0/name").textValue());
        assertEquals("movie_ranking", movies.at("/1/name").textValue());
        scopes.removeAll();
        assertTrue(json.valueToTree(service.modelOverview("token")).isEmpty());
        scopes.add(42);
        assertThrows(QueryException.class, () -> service.modelOverview("token"));
        envelope.set("data", json.valueToTree(decision("ai_query_catalog", "query.catalog")));
        assertThrows(QueryException.class, () -> service.modelOverview("token"));
    }

    @Test void malformedMissingOrConflictingCodesNeverAuthorizeAndModernLocksArePreserved() throws Exception {
        for(String raw:List.of("{\"code\":\"0\"}","{\"code\":0.1}","{}","{\"rscode\":\"0\"}","{\"code\":0,\"rscode\":\"2001\"}")) {
            var body=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(raw);
            body.set("data",json.valueToTree(decision("ai_movie_reader","movie.read")));
            when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,body));
            assertThrows(QueryException.class,()->client.evaluate("token","movie"));
        }
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,json.readTree("{\"code\":2001}")));
        assertEquals("ACCESS_DENIED",assertThrows(QueryException.class,()->client.evaluate("token","movie")).code());
    }
}
