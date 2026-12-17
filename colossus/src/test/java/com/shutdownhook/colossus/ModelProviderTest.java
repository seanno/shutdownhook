//
// MODELPROVIDERTEST.JAVA
//

package com.shutdownhook.colossus;

import java.util.ArrayList;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import static org.junit.Assert.*;

public class ModelProviderTest
{
	// +----------------------------------+
	// | Base class: factor-based tokens  |
	// +----------------------------------+

	// Minimal concrete subclass for testing the base class methods
	// without needing a Conversation or network. We set the protected
	// fields directly via a package-private constructor trick.

	private static ModelProvider makeBaseProvider(long contextSize) {
		ModelInfo info = new ModelInfo();
		info.ContextSize = contextSize;
		return new StubProvider(info);
	}

	static class StubProvider extends ModelProvider {
		StubProvider(ModelInfo info) {
			// pass null conversation; set utils to null (not needed for base tests)
			super(info);
		}
		public String serializeRequest(OpenAI.Request req) { return new Gson().toJson(req); }
		public DeserializeResult deserializeResponse(String resp) { return null; }
		public String getCompletionPath() { return "/test"; }
		public void addAuthenticationHeaders(
			com.shutdownhook.toolbox.WebRequests.Params p, String k) {}
	}

	@Test
	public void testCountTokensString_ShortString() {
		ModelProvider mp = makeBaseProvider(4096);
		long tokens = mp.countTokens("Hello");
		// 5 chars * (1/3) = 1.66 -> 1
		assertEquals(1L, tokens);
	}

	@Test
	public void testCountTokensString_LongerString() {
		ModelProvider mp = makeBaseProvider(4096);
		long tokens = mp.countTokens("Hello, World! This is a test.");
		// 29 chars * (1/3) = 9.66 -> 9
		assertEquals(9L, tokens);
	}

	@Test
	public void testCountTokensString_Empty() {
		ModelProvider mp = makeBaseProvider(4096);
		assertEquals(0L, mp.countTokens(""));
	}

	@Test
	public void testCountTokensRequest() throws Exception {
		ModelProvider mp = makeBaseProvider(4096);
		OpenAI.Request req = makeRequest("test-model", "user", "Hello!");
		long tokens = mp.countTokens(req);
		// serialized JSON is longer than raw text; just check it's positive
		// and consistent with countTokens(string)
		String serialized = mp.serializeRequest(req);
		assertEquals(mp.countTokens(serialized), tokens);
	}

	// +-------------------------------+
	// | Base class: context / budget  |
	// +-------------------------------+

	@Test
	public void testGetContextSize() {
		ModelProvider mp = makeBaseProvider(128000);
		assertEquals(128000L, mp.getContextSize());
	}

	@Test
	public void testGetInputTokenBudget() {
		ModelProvider mp = makeBaseProvider(128000);
		assertEquals(128000L - 4096L, mp.getInputTokenBudget(4096));
	}

	// +----------------------------------+
	// | Provider_OpenAI: serialize       |
	// +----------------------------------+

	// We can't construct Provider_OpenAI directly (needs Conversation),
	// so we test the serialization behavior via the JSON output patterns
	// that are unique to each mode (legacyMaxTokens vs not). We'll use
	// a thin test harness that calls the same logic.

	@Test
	public void testOpenAI_MaxCompletionTokensRename() {
		// Non-legacy mode: max_tokens -> max_completion_tokens
		Gson gson = new Gson();
		OpenAI.Request req = makeRequest("gpt-4", "user", "Hi");
		req.max_tokens = 2048L;

		// Simulate what Provider_OpenAI.serializeRequest does in non-legacy mode
		JsonObject obj = gson.toJsonTree(req).getAsJsonObject();
		if (obj.has("max_tokens")) {
			obj.add("max_completion_tokens", obj.get("max_tokens"));
			obj.remove("max_tokens");
		}
		String json = gson.toJson(obj);
		JsonObject result = JsonParser.parseString(json).getAsJsonObject();

		assertFalse(result.has("max_tokens"));
		assertTrue(result.has("max_completion_tokens"));
		assertEquals(2048L, result.get("max_completion_tokens").getAsLong());
	}

	@Test
	public void testOpenAI_LegacyKeepsMaxTokens() {
		Gson gson = new Gson();
		OpenAI.Request req = makeRequest("gpt-3.5", "user", "Hi");
		req.max_tokens = 1024L;

		// Legacy mode: just serialize directly
		String json = gson.toJson(req);
		JsonObject result = JsonParser.parseString(json).getAsJsonObject();

		assertTrue(result.has("max_tokens"));
		assertFalse(result.has("max_completion_tokens"));
	}

	// +------------------------------------------+
	// | Provider_OpenAI: deserialize             |
	// +------------------------------------------+

	@Test
	public void testOpenAI_DeserializeBasicResponse() {
		Gson gson = new Gson();
		String json = "{\"id\":\"chatcmpl-1\",\"model\":\"gpt-4\",\"choices\":[" +
			"{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Hi!\"}," +
			"\"finish_reason\":\"stop\"}]," +
			"\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}";

		OpenAI.Response resp = gson.fromJson(json, OpenAI.Response.class);

		assertEquals("chatcmpl-1", resp.id);
		assertEquals("gpt-4", resp.model);
		assertEquals(1, resp.choices.length);
		assertEquals("Hi!", resp.choices[0].message.content);
		assertEquals("stop", resp.choices[0].finish_reason);
		assertEquals(Integer.valueOf(5), resp.usage.prompt_tokens);
		assertEquals(Integer.valueOf(2), resp.usage.completion_tokens);
		assertEquals(Integer.valueOf(7), resp.usage.total_tokens);
	}

	@Test
	public void testOpenAI_DeserializeWithToolCalls() {
		Gson gson = new Gson();
		String json = "{\"id\":\"chatcmpl-2\",\"model\":\"gpt-4\",\"choices\":[" +
			"{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null," +
			"\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\"," +
			"\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"q\\\":\\\"cats\\\"}\"}}]}," +
			"\"finish_reason\":\"tool_calls\"}]," +
			"\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}";

		OpenAI.Response resp = gson.fromJson(json, OpenAI.Response.class);

		assertEquals("tool_calls", resp.choices[0].finish_reason);
		assertNotNull(resp.choices[0].message.tool_calls);
		assertEquals(1, resp.choices[0].message.tool_calls.size());
		assertEquals("call_1", resp.choices[0].message.tool_calls.get(0).id);
		assertEquals("search", resp.choices[0].message.tool_calls.get(0).function.name);
	}

	// +-------------------------------+
	// | Provider.create dispatch      |
	// +-------------------------------+

	@Test
	public void testProviderEnum_AllValuesPresent() {
		// Catch accidental removal of a provider enum value
		ModelProvider.Provider[] values = ModelProvider.Provider.values();
		assertEquals(4, values.length);
		assertNotNull(ModelProvider.Provider.valueOf("LLAMA"));
		assertNotNull(ModelProvider.Provider.valueOf("OPENAI"));
		assertNotNull(ModelProvider.Provider.valueOf("CLAUDE"));
		assertNotNull(ModelProvider.Provider.valueOf("OPENROUTER"));
	}

	// +---------+
	// | helpers |
	// +---------+

	private static OpenAI.Request makeRequest(String model, String role, String content) {
		OpenAI.Request req = new OpenAI.Request();
		req.model = model;
		req.stream = false;
		req.max_tokens = 1024L;
		req.messages = new ArrayList<OpenAI.Message>();
		OpenAI.Message msg = new OpenAI.Message();
		msg.role = role;
		msg.content = content;
		req.messages.add(msg);
		return(req);
	}
}
