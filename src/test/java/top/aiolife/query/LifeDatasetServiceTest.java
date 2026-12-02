package top.aiolife.query;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final ObjectMapper json = new ObjectMapper();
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
        assertEquals("9007199254740993",result.at("/result/"+dataset.root()+"/0/id").textValue());
        assertEquals(dataset.release(),result.path("schemaVersion").asText());
        verify(access).evaluate("token",name); verifyNoMoreInteractions(access);
        when(access.evaluate("token",name)).thenThrow(QueryException.denied());
        assertThrows(QueryException.class,()->service.execute("token",request(dataset,"id")));
    }

    @Test void lockedDatasetIsOmittedFromCatalogWithoutHidingOtherBusinesses() {
        when(access.evaluateCatalog("token")).thenReturn(new AccessClient.CatalogAccess(user,
                QueryDatasets.all().stream().map(QueryDatasets.Dataset::accessDataset).filter(name -> !name.equals("movie"))
                        .collect(java.util.stream.Collectors.toSet())));
        when(access.evaluate("token", "catalog")).thenReturn(user);
        when(access.evaluate("token","movie")).thenThrow(new QueryException("SECONDARY_LOCK_REQUIRED",403,"fixture"));
        var catalog=json.valueToTree(service.catalog("token",null));
        assertEquals(6,catalog.size());
        verify(access).evaluateCatalog("token");
        verifyNoMoreInteractions(access);
        for(var entry:catalog) {
            assertNotEquals("movie",entry.path("name").asText());
            assertNotEquals("movie_ranking",entry.path("name").asText());
            assertFalse(entry.has("graphqlSdl"));
            assertFalse(entry.has("fields"));
            assertTrue(entry.has("description"));
        }
        assertThrows(QueryException.class,()->service.catalog("token","movie"));
    }

    @Test void describeProvidesOnlyTheSelectedSchemaAndExecutableConstraints() {
        when(access.evaluate("token", "catalog")).thenReturn(user);
        when(access.evaluate("token", "read_record")).thenReturn(user);
        var detail = json.valueToTree(service.catalog("token", "read_record"));
        assertTrue(detail.has("graphqlSdl"));
        assertEquals("read-record-v5", detail.path("releaseId").asText());
        assertEquals(4, detail.at("/fields/status/values").size());
        assertEquals(10000, detail.at("/limits/maxOffset").asInt());
        assertFalse(detail.has("schemaVersion"));
        assertFalse(detail.has("policyVersion"));
    }

    @Test void currencyStaysExactAndUndeclaredFieldsAreRejected() throws Exception {
        var dataset=QueryDatasets.named("event_record"); when(access.evaluate("token","event_record")).thenReturn(user);
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,
            json.readTree("{\"data\":{\"eventRecords\":[{\"id\":\"1\",\"ticketPrice\":\"12345678.99\"}]}}")));
        assertEquals("12345678.99",json.valueToTree(service.execute("token",request(dataset,"id ticketPrice"))).at("/result/eventRecords/0/ticketPrice").textValue());
        when(http.post(any(),anyMap(),any(),anyInt(),anyInt())).thenReturn(new BoundedHttp.Response(200,
            json.readTree("{\"data\":{\"eventRecords\":[{\"id\":\"1\",\"ticketPrice\":\"19.99\",\"orderNumber\":\"private\"}]}}")));
        assertThrows(QueryException.class,()->service.execute("token",request(dataset,"id ticketPrice")));
    }

    @Test void modelMetadataFollowsPublishedCapabilitiesAndHidesInternalRelationFields() {
        when(access.evaluate("token", "catalog")).thenReturn(user);
        when(access.evaluate("token")).thenReturn(user);
        var detail = json.valueToTree(service.catalog("token", "time_record"));
        assertEquals("时迹", detail.path("title").asText());
        assertEquals("timeRecords", detail.path("root").asText());
        assertEquals("timeRecordStats", detail.path("statsRoot").asText());
        assertTrue(detail.at("/fields/date/sortable").asBoolean());
        assertEquals("countDistinct", detail.at("/fields/date/distinctFunctions/0").asText());
        assertEquals("分钟", detail.at("/fields/durationMinutes/unit").asText());
        assertEquals(3, detail.at("/fields/durationMinutes/aggregateFunctions").size());
        assertEquals("String", detail.at("/fields/date/graphqlType").asText());
        assertFalse(detail.at("/fields/description/sortable").asBoolean());
        assertEquals("TimeCategory", detail.at("/relations/category/typeName").asText());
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
