/*
** MODELPROVIDER.JAVA
**
** Every problem is a normalization problem.
*/

package com.shutdownhook.colossus;

import java.util.logging.Logger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.shutdownhook.toolbox.Easy;
import com.shutdownhook.toolbox.WebRequests;

public abstract class ModelProvider
{
	private static final double CHAR_TO_TOKEN_FACTOR = (1d / 3.0d); // conservative

	public ModelProvider(Conversation conversation, ModelInfo info) {
		this.conversation = conversation;
		this.utils = conversation.getUtils();
		this.info = info;
	}

	// test-only constructor (no conversation/utils needed)
	protected ModelProvider(ModelInfo info) {
		this.info = info;
	}

	public ModelInfo getInfo() { return(info); }

	// Context Size - hardcoded in model info
	
	public long getContextSize() {
		return(info.ContextSize);
	}
	
	public long getInputTokenBudget(long maxOutputTokens) {
		return(getContextSize() - maxOutputTokens);
	}

	// Token Counting - simple, conservative factor-based approach
	
	public long countTokens(String input) {
		return((long)(((double)input.length()) * CHAR_TO_TOKEN_FACTOR)); }
	
	public long countTokens(OpenAI.Request request) throws Exception {
		return(countTokens(serializeRequest(request)));
	}

	// Request Marshalling
	
	public abstract String serializeRequest(OpenAI.Request request) throws Exception;

	public static class DeserializeResult
	{
		public OpenAI.Response Response = new OpenAI.Response();
		public JsonObject UsageDetails;
	}
	
	public abstract DeserializeResult deserializeResponse(String response) throws Exception;

	// Request Logistics

	public abstract String getCompletionPath();
	public abstract void addAuthenticationHeaders(WebRequests.Params params, String apiKey);

	// Members
	
	protected Conversation conversation;
	protected Utility utils;
	protected ModelInfo info;
	
	protected final static Logger log = Logger.getLogger(ModelProvider.class.getName());

	// +----------------------+
	// | ModelProvider.create |
	// +----------------------+

	public static enum Provider
	{
		LLAMA,
		OPENAI,
		CLAUDE,
		OPENROUTER
	}
	
	public static ModelProvider create(Conversation conversation) throws Exception {
		
		Conversation.Config ccfg = conversation.getConfig();
		ModelInfo info = ccfg.ModelInfo;
		if (info == null || info.Provider == null) {
			info = ModelInfo.getModelInfo(ccfg.Model, ccfg.ModelsTsvPath);
		}
		
		switch (info.Provider) {

			case CLAUDE:
				return(new Provider_Claude(conversation, info));
				
			case LLAMA:
				return(new Provider_Llama(conversation, info));

			case OPENROUTER:
				return(new Provider_OpenRouter(conversation, info));

			default:
			case OPENAI:
				return(new Provider_OpenAI(conversation, info, false));
		}
	}

	// +-----------------+
	// | Provider_OpenAI |
	// +-----------------+

	public static class Provider_OpenAI extends ModelProvider
	{
		public Provider_OpenAI(Conversation conversation, ModelInfo info, boolean legacyMaxTokens) throws Exception {
			super(conversation, info);
			this.legacyMaxTokens = legacyMaxTokens;
		}
		
		public String getCompletionPath() { return("/v1/chat/completions"); }

		public void addAuthenticationHeaders(WebRequests.Params params, String apiKey) {
			params.addHeader("Authorization", "Bearer " + apiKey);
		}

		public String serializeRequest(OpenAI.Request request) throws Exception {

			if (legacyMaxTokens) {
				// provider expects max_tokens
				return(utils.getCompactGson().toJson(request));
			}

			// provider expects max_completion_tokens
			JsonObject req = utils.getGson().toJsonTree(request).getAsJsonObject();
			if (req.has("max_tokens")) {
				req.add("max_completion_tokens", req.get("max_tokens"));
				req.remove("max_tokens");
			}
			
			return(utils.getCompactGson().toJson(req));
		}
		
		public ModelProvider.DeserializeResult deserializeResponse(String response) throws Exception {
			
			DeserializeResult result = new DeserializeResult();
			JsonObject jsonResponse = JsonParser.parseString(response).getAsJsonObject();
			result.Response = utils.getGson().fromJson(jsonResponse, OpenAI.Response.class);
			
			result.UsageDetails = new JsonObject();
			result.UsageDetails.add("usage", jsonResponse.get("usage"));
			result.UsageDetails.add("timings", jsonResponse.get("timings"));

			return(result);
		}

		private boolean legacyMaxTokens;
	}
	
	// +---------------------+
	// | Provider_OpenRouter |
	// +---------------------+

	public static class Provider_OpenRouter extends Provider_OpenAI
	{
		public static class Config 
		{
			public String SessionId;
		}

		public Provider_OpenRouter(Conversation conversation, ModelInfo info) throws Exception {
			super(conversation, info, true);
			
			JsonObject cfgJson = conversation.getConfig().ModelProviderConfig;
			this.cfg = (cfgJson == null ? new Config() : utils.getGson().fromJson(cfgJson, Config.class));
		}

		public String serializeRequest(OpenAI.Request request) throws Exception {
			
			JsonObject req = utils.getGson().toJsonTree(request).getAsJsonObject();
			
			String reasoningEffort = conversation.getConfig().ReasoningEffort;
			if (reasoningEffort != null) {
				JsonObject reasoning = new JsonObject();
				reasoning.addProperty("effort", reasoningEffort);
				req.add("reasoning", reasoning);
			}

			if (cfg.SessionId != null) {
				req.addProperty("session_id", cfg.SessionId);
			}

			// note this allows you to override any root level request element
			if (this.info.ExtraConfig != null) {
				JsonObject extras = JsonParser.parseString(this.info.ExtraConfig).getAsJsonObject();
				for (String key : extras.keySet()) req.add(key, extras.get(key));
			}
			
			return(utils.getCompactGson().toJson(req));
		}

		private Config cfg;
	}

	// +----------------+
	// | Provider_Llama |
	// +----------------+

	public static class Provider_Llama extends Provider_OpenAI
	{
		public static class Config
		{
			public String TokenizePath = "/tokenize";
			public String InputTokensPath = "/v1/chat/completions/input_tokens";
			public String PropsPathPrefix = "/props?model=";
		}
		
		public Provider_Llama(Conversation conversation, ModelInfo info) throws Exception {
			super(conversation, info, true);
			JsonObject cfgJson = conversation.getConfig().ModelProviderConfig;
			this.cfg = (cfgJson == null ? new Config() : utils.getGson().fromJson(cfgJson, Config.class));
			setupModelProps();
		}

		public long getContextSize() {
			return(modelProps.default_generation_settings.n_ctx);
		}

		// countTokens (two flavors)

		public long countTokens(OpenAI.Request request) throws Exception {

			try {
				String post = serializeRequest(request);

				String url = Easy.urlPaste(info.ApiUrl, cfg.InputTokensPath);
				String body = utils.simpleFetchUrl(url, post);
				JsonObject jsonResponse = JsonParser.parseString(body).getAsJsonObject();

				return(jsonResponse.get("input_tokens").getAsLong());
				
			}
			catch (Exception e) {
				log.warning(Easy.exMsg(e, "countTokens(request)", true));
				return(super.countTokens(request));
			}
		}

		public long countTokens(String input) {

			try {
				JsonObject jsonPost = new JsonObject();
				jsonPost.addProperty("model", info.ApiId);
				jsonPost.addProperty("content", input);

				String post = jsonPost.toString();
				String url = Easy.urlPaste(info.ApiUrl, cfg.TokenizePath);
				String body = utils.simpleFetchUrl(url, post);
				JsonObject jsonResponse = JsonParser.parseString(body).getAsJsonObject();

				return(jsonResponse.get("tokens").getAsJsonArray().size());
			}
			catch (Exception e) {
				log.warning(Easy.exMsg(e, "countTokens(string)", true));
				return(super.countTokens(input));
			}
		}

		// ModelProps

		// (Note this structure is overkill for just context size; but it seems likely
		//  that we'll want more data than that someday so easy to leave like this.)
		
		public static class GenerationSettings
		{
			public long n_ctx;
		}
	
		public static class ModelProps
		{
			public GenerationSettings default_generation_settings;
		}

		private final static int MODEL_PROPS_DELAY_MS = 2000;
		private final static int MODEL_PROPS_RETRY_LIMIT = 3;
	
		private void setupModelProps() throws Exception {

			int tries = 0;
		
			while (true) {
			
				try {
					++tries;
					trySetupModelProps();
					return;
				}
				catch (Exception e) {
				
					if (tries < MODEL_PROPS_RETRY_LIMIT) {
						log.info("(Hopefully) transient ex getting model props; will retry: " + e.toString());
						Thread.sleep(MODEL_PROPS_DELAY_MS);
					}
					else {
						log.severe("FATAL ex getting model props: " + e.toString());
						return;
					}
				}
			}
		}

		private void trySetupModelProps() throws Exception {
			String url = Easy.urlPaste(info.ApiUrl, cfg.PropsPathPrefix + Easy.urlEncode(info.ApiId));
			String body = utils.simpleFetchUrl(url, null);
			this.modelProps = utils.getGson().fromJson(body, ModelProps.class);
		}

		// members
		
		private Config cfg;
		private ModelProps modelProps;
	}
	
	// +-----------------+
	// | Provider_Claude |
	// +-----------------+

	public static class Provider_Claude extends ModelProvider
	{
		public static class Config
		{
			public boolean AutomaticCaching = true;
		}
		
		public Provider_Claude(Conversation conversation, ModelInfo info) throws Exception {
			super(conversation, info);

			JsonObject cfgJson = conversation.getConfig().ModelProviderConfig;
			this.cfg = (cfgJson == null ? new Config() : utils.getGson().fromJson(cfgJson, Config.class));
		}
		
		public String serializeRequest(OpenAI.Request request) throws Exception {
			return(Claude.serializeRequest(request, cfg.AutomaticCaching, utils.getCompactGson()));
		}
		
		public DeserializeResult deserializeResponse(String response) throws Exception {
			return(Claude.deserializeResponse(response, utils.getGson()));
		}
		
		public String getCompletionPath() { return("/v1/messages"); }
		
		public void addAuthenticationHeaders(WebRequests.Params params, String apiKey) {
			params.addHeader("x-api-key", apiKey);
			params.addHeader("anthropic-version", "2023-06-01");
		}

		private Config cfg;
	}

}

