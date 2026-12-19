package top.aiolife.query;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LifeDatasetServiceTest {
    private final JsonMapper json = new JsonMapper();
    private final AccessClient access = mock(AccessClient.class);
    private final ExecutionStore store = mock(ExecutionStore.class);
    private final BoundedHttp http = mock(BoundedHttp.class);
    private final QueryAudit audit = mock(QueryAudit.class);
    private final AccessClient.Access user = new AccessClient.Access("9007199254740993","aio-life-query","fixture","login",Long.MAX_VALUE);
    private final QueryService service;
    LifeDatasetServiceTest() throws Exception {
        service = new QueryService(access,new QueryCompiler(json),store,http,audit,
            new QueryProperties(URI.create("http://auth"),URI.create("http://hasura"),"s".repeat(32),"w".repeat(32),Path.of("unused")),json);
        when(store.acquire(user.userId())).thenReturn(mock(ExecutionStore.Lease.class));
        when(store.issue(eq(user),anyString(),any())).thenReturn("ticket");
    }
    private QueryCompiler.Request request(QueryDatasets.Dataset dataset, String fields) {
        return new QueryCompiler.Request(dataset.domain(),dataset.release(),dataset.release(),"Recent",
            dataset.example().replace("{id}","{"+fields+"}"),json.createObjectNode().put("start","2026-09-01").put("end","2026-10-01"));
    }

    @ParameterizedTest @ValueSource(strings={"exercise_record","read_record","movie","b_video","event_record"})
    void detailsPreserveIdsAndAuthorizeTheDatasetOnce(String name) throws Exception {
        var dataset=QueryDatasets.named(name);
        when(access.evaluate("token",name)).thenReturn(user);
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,
            json.readTree("{\"data\":{\""+dataset.root()+"\":[{\"id\":9007199254740993}]}}")));
        var result=json.valueToTree(service.execute("token",request(dataset,"id")));
        assertEquals("9007199254740993",result.at("/result/"+dataset.root()+"/0/id").stringValue());
        assertEquals(dataset.release(),result.path("schemaVersion").asString());
        verify(access).evaluate("token",name); verifyNoMoreInteractions(access);
        when(access.evaluate("token",name)).thenThrow(QueryException.denied());
        assertThrows(QueryException.class,()->service.execute("token",request(dataset,"id")));
    }

    @Test void catalogReturnsEveryPublishedDatasetAfterOneCredentialCheck() {
        when(access.evaluate("token", "catalog")).thenReturn(user);
        var catalog = json.valueToTree(service.catalog("token", null));
        assertEquals(QueryDatasets.all().size(), catalog.size());
        assertTrue(catalog.findValuesAsString("name").containsAll(java.util.List.of("movie", "movie_ranking", "income_month")));
        verify(access).evaluate("token", "catalog");
        verifyNoMoreInteractions(access);
        for (var entry : catalog) {
            assertFalse(entry.has("graphqlSdl"));
            assertFalse(entry.has("fields"));
            assertTrue(entry.has("description"));
        }
    }

    @Test void describeProvidesOnlyTheSelectedSchemaAndExecutableConstraints() {
        when(access.evaluate("token", "catalog")).thenReturn(user);
        when(access.evaluate("token", "read_record")).thenReturn(user);
        var detail = json.valueToTree(service.catalog("token", "read_record"));
        assertTrue(detail.has("graphqlSdl"));
        assertEquals("read-record-v5", detail.path("releaseId").asString());
        assertEquals(4, detail.at("/fields/status/values").size());
        assertEquals(10000, detail.at("/limits/maxOffset").asInt());
        assertFalse(detail.has("schemaVersion"));
        assertFalse(detail.has("policyVersion"));
    }

    @Test void currencyStaysExactAndUndeclaredFieldsAreRejected() throws Exception {
        var dataset=QueryDatasets.named("event_record"); when(access.evaluate("token","event_record")).thenReturn(user);
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,
            json.readTree("{\"data\":{\"eventRecords\":[{\"id\":\"1\",\"ticketPrice\":\"12345678.99\"}]}}")));
        assertEquals("12345678.99",json.valueToTree(service.execute("token",request(dataset,"id ticketPrice"))).at("/result/eventRecords/0/ticketPrice").stringValue());
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,
            json.readTree("{\"data\":{\"eventRecords\":[{\"id\":\"1\",\"ticketPrice\":\"19.99\",\"orderNumber\":\"private\"}]}}")));
        assertThrows(QueryException.class,()->service.execute("token",request(dataset,"id ticketPrice")));
    }

    @Test void modelMetadataFollowsPublishedCapabilitiesAndHidesInternalRelationFields() {
        when(access.evaluate("token", "catalog")).thenReturn(user);
        when(access.evaluate("token")).thenReturn(user);
        var detail = json.valueToTree(service.catalog("token", "time_record"));
        assertEquals("时迹", detail.path("title").asString());
        assertEquals("timeRecords", detail.path("root").asString());
        assertEquals("timeRecordStats", detail.path("statsRoot").asString());
        assertTrue(detail.at("/fields/date/sortable").asBoolean());
        assertEquals("countDistinct", detail.at("/fields/date/distinctFunctions/0").asString());
        assertEquals("分钟", detail.at("/fields/durationMinutes/unit").asString());
        assertEquals(3, detail.at("/fields/durationMinutes/aggregateFunctions").size());
        assertEquals("String", detail.at("/fields/date/graphqlType").asString());
        assertFalse(detail.at("/fields/description/sortable").asBoolean());
        assertEquals("TimeCategory", detail.at("/relations/category/typeName").asString());
        assertEquals(2, detail.at("/relations/category/fields").size());
        assertTrue(detail.at("/relations/category/fields").has("name"));
        assertFalse(detail.at("/relations/category/fields").has("recordId"));
        assertFalse(detail.at("/relations/category/fields").has("userId"));
        for (String secret : new String[]{"nativeSql", "sourceField", "targetField", "collection", "sqlType", "column"})
            assertFalse(detail.toString().contains("\"" + secret + "\""), secret);
    }

    @Test void webhookUsesOnlyTheDatasetStoredInTheSingleUseTicket() {
        when(store.consume("ticket")).thenReturn(new ExecutionStore.Ticket(user,"query","hash","movie-v3",Long.MAX_VALUE,"movie"));
        assertEquals(Map.of("x-hasura-role","ai_movie_reader","x-hasura-user-id",user.userId()),service.webhook("ticket"));
        verifyNoInteractions(access);
    }
}
