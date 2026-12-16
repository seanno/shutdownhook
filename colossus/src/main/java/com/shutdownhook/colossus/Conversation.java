//
// CONVERSATION.JAVA
// OpenAI formats (with some llama.cpp dependency where noted)
//

package com.shutdownhook.colossus;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.jsoup.Jsoup;

import com.shutdownhook.toolbox.Easy;
import com.shutdownhook.toolbox.WebRequests;

public class Conversation implements Closeable
{
	// +------------------+
	// | Setup & Teardown |
	// +------------------+

	// marker for smartypath-based system prompt
	private final static String SYSTEM_PROMPT_SP_MARKER = "sp:";
	
	public static class Config
	{
		public String Model;

		public ModelInfo ModelInfo; // null = lookup in ModelsTsvPath
		public JsonObject ModelProviderConfig;
		public String ModelsTsvPath = "@models.tsv";

		public ToolCalling.ToolClass[] ToolClasses;
		public long ToolTimeoutMillis = (10 * 60 * 1000); // 10 minutes

		public String ApiKey_S; // smarty
		
		public Utility.Config Utility = new Utility.Config();
		public Environment.Config Environment = new Environment.Config();
		public Boolean AutoEnv = true;

		// USE getSystemPrompt / setSystemPrompt!
		// if the field starts with SYSTEM_PROMPT_SP_MARKER it's loaded using
		// Easy.stringFromSmartyPath, otherwise a direct string is assumed
		private String SystemPrompt;

		public int MaxTurns = 50;

		public String ReasoningEffort;
		public double Temperature = 0.0d;
		public long MaxTokens = 4096; 
		public long MaxTokensCeilingDivisor = 4; // context length / divisor == ceiling

		public String VerboseLogPath;

		public int PruneTruncationLength = 100;

		public int SummaryTokenBudgetPct = 80;

		public String ConversationTooLargeMessage =
			"This conversation has grown too large to fit into model context, even after " +
			"attempts to prune old content. Please start a new conversation to continue.";

		public String GenMaxMessage =
			"Your response was too long for the system to process and was lost. " +
			"I've tried to increase the space available, but please try to be more concise.";

		public String TurnLimitMessage =
			"You've hit the configured turn limit for this conversation; this will be the " +
			"last message before returning to the original caller.";

		public String SummarizePrompt =
			"Summarize the provided text. Your summary should be as short as possible " +
			"while maintaining enough fidelity to be useful as a substitute for the text " +
			"in a chat history. ";

		public String SummarizeCompactPrompt =
			"The target audience is you, not a human reader, so use " +
			"shorthand and eliminate grammatical constructions that inflate reponse size " +
			"without adding content value.";

		public String SummarizeChunkPrompt =
			" The text you are summarizing is part of a larger document.";

		public String SummarizePreviousPrompt =
			" Previous sections have been summarized like this: ";

		public String SummarizeSynthesisPrompt =
			"These summaries were created by iteratively summarizing sections of a single " +
			"large document. Please blend them together into a single coherent summary.";

		public static Config fromJson(String json) {
			return(new Gson().fromJson(json, Config.class));
		}

		public String toJson() {
			return(new Gson().toJson(this));
		}

		public Config cloneConfig() {
			return(fromJson(toJson())); // round trip for clean clone
		}

		public Config override(Path overridePath) throws Exception {
			
			if (!Files.exists(overridePath)) return(cloneConfig());
			
			JsonObject thisCfg = JsonParser.parseString(toJson()).getAsJsonObject();

			String overrideJson = Easy.stringFromFile(overridePath.toString());
			JsonObject overrideCfg = JsonParser.parseString(overrideJson).getAsJsonObject();

			for (String key : overrideCfg.keySet()) thisCfg.add(key, overrideCfg.get(key));

			return(fromJson(thisCfg.toString()));
		}

		public String getSystemPrompt() throws IOException {

			if (SystemPrompt == null) return(null);
			if (!SystemPrompt.startsWith(SYSTEM_PROMPT_SP_MARKER)) return(SystemPrompt);

			// we could cache this --- but it's only injected into the message history
			// once, so that doesn't really buy us anything, so don't bother.
			int cchMarker = SYSTEM_PROMPT_SP_MARKER.length();
			return(Easy.stringFromSmartyPath(SystemPrompt.substring(cchMarker)));
		}

		public void setSystemPrompt(String newSystemPrompt) {
			this.SystemPrompt = newSystemPrompt;
		}

		public void appendToSystemPrompt(String toAppend) throws IOException{
			String existingSystemPrompt = getSystemPrompt();
			if (existingSystemPrompt == null) existingSystemPrompt = "";
			setSystemPrompt(existingSystemPrompt + toAppend);
		}
	}

	public Conversation(Config cfg) throws Exception {
		this.cfg = cfg;
		this.environment = new Environment(cfg.Environment);
		this.utils = new Utility(cfg.Utility);
		this.toolCalling = new ToolCalling(cfg.ToolClasses, this);
		this.reset();

		try {
			this.provider = ModelProvider.create(this);
			this.limits = provider.getLimits();
		}
		catch (Exception e) {
			this.close();
			throw e;
		}
	}

	public void close() {
		Easy.safeClose(utils);
	}

	public Config getConfig() { return(cfg); }
	public ToolCalling.Tool findTool(String name) { return(toolCalling.find(name)); }
	public Utility getUtils() { return(utils); }
	public Environment getEnv() { return(environment); }

	// +----------------+
	// | addUserMessage |
	// +----------------+

	public OpenAI.Message addUserMessage(String input) throws IOException {
		return(addUserMessage(input, null));
	}
	
	public OpenAI.Message addUserMessage(String input, String imageUrl) throws IOException {
		if (input != null && cfg.AutoEnv) input = environment.getTimeStamp() + input;
		return(addMessage(input, imageUrl, OpenAI.ROLE_USER));
	}

	public OpenAI.Message addAssistantMessage(String input) throws IOException {
		return(addMessage(input, null, OpenAI.ROLE_ASST));
	}

	public OpenAI.Message addMessage(String input, String imageUrl, String role) throws IOException {

		ensureSystemMessage();

		OpenAI.Message message = null;

		if (input != null) {
			message = makeMessage(role, input, imageUrl);
			messageHistory.add(message);
		}

		return(message);
	}

	private void ensureSystemMessage() throws IOException {

		if (messageHistory.size() > 0) return;

		StringBuilder sb = new StringBuilder();

		String effectiveSystemPrompt = cfg.getSystemPrompt();
		if (!Easy.nullOrEmpty(effectiveSystemPrompt)) sb.append(effectiveSystemPrompt);

		if (cfg.AutoEnv) {
			sb.append(environment.getLocation());
			sb.append(environment.getTimeZone());
		}

		if (sb.length() > 0) messageHistory.add(makeSystemMessage(sb.toString()));
	}

	// +--------+
	// | prompt |
	// +--------+

	public String safePrompt(String input) {
		return(safePrompt(input, null));
	}

	public String safePrompt(String input, String imageUrl) {
		try { 
			return(prompt(input, imageUrl));
		}
		catch (Exception e) {
			log.severe(Easy.exMsg(e, "safePrompt", true));
			archiveToTemp();
			return(e.toString());
		}
	}

	public String prompt(String input) throws Exception {
		return(prompt(input, null));
	}
	
	public String prompt(String input, String imageUrl) throws Exception {
		Path verboseLogPath = getVerboseLogPath();
		maxTokensEffective = cfg.MaxTokens;
		int turns = 0;
		String response = promptOne(input, imageUrl, turns, verboseLogPath);
		while (response == null && !turnLimit(turns++)) {
			if (turnLimit(turns)) {
				log.warning("turn limit reached");
				messageHistory.add(makeUserMessage(cfg.TurnLimitMessage));
			}
			response = promptOne(null, null, turns, verboseLogPath);
		}

		pruneReasoning();
		return(response);
	}

	private boolean turnLimit(int turns) {
		if (cfg.MaxTurns == 0) return(false);
		return(turns >= cfg.MaxTurns);
	}
	
	private String promptOne(String input, String imageUrl,
							 int turnIndex, Path verboseLogPath) throws Exception {

		String request = makeRequestBody(input, imageUrl);

		if (request == null) return(cfg.ConversationTooLargeMessage);

		log.info(String.format("Request started, length=%d", request.length()));
		long startNanos = System.nanoTime();

		String body = null;
		ModelProvider.DeserializeResult result = null;
		OpenAI.Response response = null;
		
		try {
			body = sendRequest(provider.getCompletionPath(), request);
			result = provider.deserializeResponse(body);
			response = result.Response;

			if (response.choices == null || response.choices.length != 1) {
				throw new Exception(String.format("No unique choice in response: %s", body));
			}
		}
		catch (Exception sendEx) {
			maybeVerboseLog(verboseLogPath, turnIndex, request, "null", "exception");
			throw sendEx;
		}

		OpenAI.Choice choice = response.choices[0];
		messageHistory.add(choice.message);

		maybeVerboseLog(verboseLogPath, turnIndex, request, body, choice.finish_reason);

		// stats
		String content = choice.message.getContentText();
		int contentLength = (content == null ? -1 : content.length());
		int reasoningLength = (choice.message.getReasoning() == null ? -1 : choice.message.getReasoning().length());

		log.info(String.format("Stats (%s): ms: %d, prompt: %d, completion: %d, total: %d, PPS: %f [cl=%d, rcl=%d]",
							   choice.finish_reason,
							   (System.nanoTime() - startNanos) / 1000000,
							   response.usage.prompt_tokens,
							   response.usage.completion_tokens,
							   response.usage.total_tokens,
							   (response.timings == null ? -1d : response.timings.predicted_per_second),
							   contentLength, reasoningLength));

		if (result.UsageDetails != null) log.info("Stats Detail: " + result.UsageDetails.toString());

		String tag = "";
		
		switch (choice.finish_reason) {

			case OpenAI.FINISH_REASON_TOOLS:
				// if any tools return a ToolResponse with Stop == true, that
				// content will come through here, and the message will be interpreted
				// as a STOP message by design.
				return(callTools(choice.message.tool_calls));
				
			case OpenAI.FINISH_REASON_TRUNC:
				log.info(String.format("Hit generation max: %d", maxTokensEffective));
				choice.message.tool_calls = null; // this prevents truncated/invalid json in arguments
				if (tryIncreaseMaxTokens()) {
					messageHistory.add(makeUserMessage(cfg.GenMaxMessage));
					log.info(String.format("increased max effective tokens to %d", maxTokensEffective));
					return(null);
				}
				log.warning("Unable to increase max tokens; terminating prompt.");
				return(CONTENT_TRUNCATED);

			case OpenAI.FINISH_REASON_FILTER:
				log.warning("OOPS: Hit filter");
				return(CONTENT_FILTERED);

			default:
			case OpenAI.FINISH_REASON_OK:
				String text = choice.message.getContentText();
				return(text == null ? "" : text);
		}
	}

	// +------------+
	// | getHistory |
	// +------------+

	public String history() {
		return(utils.getGson().toJson(messageHistory));
	}

	// +-------+
	// | reset |
	// +-------+

	public void reset() {
		this.messageHistory = new ArrayList<OpenAI.Message>();
	}

	// +-----------+
	// | summarize |
	// +-----------+

	// accepts file:// and http(s):// input as well; 
	// converts input to text from html as needed

	public String summarize(String input, boolean compact) throws IOException {

		Conversation.Config cfgSummary = cfg.cloneConfig();
		cfgSummary.ToolClasses = null;
		cfgSummary.setSystemPrompt(cfg.SummarizePrompt);
		if (compact) cfgSummary.appendToSystemPrompt(cfg.SummarizeCompactPrompt);

		try {
			String fetched = fetchInput(input);
			if (Easy.nullOrEmpty(fetched)) return("");

			// these are VERY rough estimates (not template, etc.)
			// thus the SummaryTokenBudgetPct fudge factor
			
			long tokens = limits.countTokens(fetched);
			long budget = limits.getInputTokenBudget(maxTokensEffective);
			long chunkSize = budget * cfg.SummaryTokenBudgetPct / 100;
			int chunks = (int) ((tokens + chunkSize - 1) / chunkSize);

			log.info(String.format("summarizing in %d chunk%s (tokens=%d,budget=%d)",
								   chunks, (chunks == 1 ? "" : "s"), tokens, budget));

			// simple case
			if (chunks == 1) return(summarizeChunk(cfgSummary, fetched));

			// chunked case --- collect up the chunk summaries, then combine them 
			// into a single global one. Note we are playing lots of games with 
			// cfgSummary.SystemPrompt ... careful!
			cfgSummary.appendToSystemPrompt(cfg.SummarizeChunkPrompt);
			int cchChunk = (fetched.length() + chunks - 1) / chunks;
			log.info(String.format("summarizing in %d chunks of size %d", chunks, cchChunk));

			int ichSummariesStart = 0;
			
			for (int i = 0; i < chunks; ++i) {

				int ichStart = (i * cchChunk);
				int ichEnd = Math.min(ichStart + cchChunk, fetched.length());
				String chunkSummary = summarizeChunk(cfgSummary, fetched.substring(ichStart, ichEnd));

				if (i == 0) {
					cfgSummary.appendToSystemPrompt(cfg.SummarizePreviousPrompt);
					ichSummariesStart = cfgSummary.getSystemPrompt().length();
				}
				else {
					cfgSummary.appendToSystemPrompt("\n-----\n");
				}

				cfgSummary.appendToSystemPrompt(chunkSummary);
			}

			String summaries = cfgSummary.getSystemPrompt().substring(ichSummariesStart);
			cfgSummary.setSystemPrompt(cfg.SummarizeSynthesisPrompt);
			return(summarizeChunk(cfgSummary, summaries));
		}
		catch (Exception e) {
			log.severe(Easy.exMsg(e, "summarize", true));
			return("");
		}
	}

	private String summarizeChunk(Conversation.Config cfg, String chunk) throws Exception {
		Conversation summaryConversation = null;

		try {
			summaryConversation = new Conversation(cfg);
			return(summaryConversation.prompt(chunk));
		}
		finally {
			if (summaryConversation != null) summaryConversation.close();
		}
	}

	private String fetchInput(String input) throws Exception {

		if (input.startsWith("file://")) {
			String ret = Easy.stringFromFile(input.substring(7));
			if (input.endsWith(".htm") || input.endsWith(".html")) ret = Jsoup.parse(ret).text();
			return(ret);
		}

		if (input.startsWith("https://") || input.startsWith("http://")) {
			return(utils.simpleFetchUrlText(input));
		}

		return(input);
	}

	// +---------------+
	// | archive       |
	// | archiveToTemp |
	// +---------------+

	public void archiveToTemp() {
		try { archive(Files.createTempDirectory("colossus")); }
		catch (Exception e) { log.severe(Easy.exMsg(e, "archiveToTemp", false)); }
	}
	
	public void archive(Path path) {
		archive(path, "conversation");
	}

	public void archive(Path path, String label) {

		try {
			String fileNameFormat = label + "-" + getEnv().getFileStamp() + "%s.json";
		
			Path archiveFile;
			int counter = 0;
		
			do {
				String tag = (counter == 0 ? "" : "-" + Integer.toString(counter));
				archiveFile = path.resolve(String.format(fileNameFormat, tag));
				counter++;
			}
			while (Files.exists(archiveFile));

			Easy.stringToFile(archiveFile.toString(), history());
			log.info("archived conversation to: " + archiveFile.toString());
		}
		catch (Exception e) {
			log.severe(Easy.exMsg(e, "archiveConversation", true));
		}
	}
	
	// +-----------+
	// | callTools |
	// +-----------+

	private String callTools(List<OpenAI.ToolCall> toolCalls) throws Exception {

		// start the calls going
		List<CompletableFuture<ToolCalling.ToolResponse>> futures =
			new ArrayList<CompletableFuture<ToolCalling.ToolResponse>>();
		
		for (int i = 0; i < toolCalls.size(); ++i) {
			OpenAI.ToolCall call = toolCalls.get(i);
			futures.add(toolCalling.callAsync(call.function.name, call.function.arguments));
		}

		// collect the results --- walking in order so the results are presented
		// in request order (important for ollama even if it is pretending to be openai).
		//
		// regular content -> message history
		// stop content -> string to return from this method

		StringBuilder sb = new StringBuilder();
		
		for (int i = 0; i < toolCalls.size(); ++i) {
			
			OpenAI.ToolCall call = toolCalls.get(i);
			ToolCalling.ToolResponse toolResponse =
				futures.get(i).get(cfg.ToolTimeoutMillis, TimeUnit.MILLISECONDS);

			if (toolResponse.Stop) {
				if (sb.length() > 0) sb.append("\n");
				sb.append(toolResponse.Content);
			}
			else {
				OpenAI.Message msg = makeToolMessage(toolResponse.Content, call.id, call.function.name);
				messageHistory.add(msg);
			}
		}

		return(sb.length() == 0 ? null : sb.toString());
	}

	// +-----------------+
	// | Message Helpers |
	// +-----------------+

	private String sendRequest(String path, String json) throws Exception {
		
		WebRequests.Params webParams = new WebRequests.Params();

		if (json != null) {
			webParams.Body = json;
			webParams.setContentType("application/json");
		}
		
		if (cfg.ApiKey_S != null) {
			String resolvedApiKey = Easy.smartyGetProperty(cfg.ApiKey_S);
			provider.addAuthenticationHeaders(webParams, resolvedApiKey);
		}

		String url = Easy.urlPaste(provider.getInfo().ApiUrl, path);
		WebRequests.Response webResponse = utils.getRequests().fetch(url, webParams);
		
		if (!webResponse.successful()) {
			//System.out.println(webResponse.toString());
			log.warning(webResponse.toString());
			webResponse.throwException("completion");
		}

		return(webResponse.Body);
	}
	
	private String makeRequestBody(String input, String imageUrl) throws Exception {
		
		OpenAI.Request req = new OpenAI.Request();
		
		req.model = provider.getInfo().ApiId;
		req.stream = false;

		if (cfg.ReasoningEffort != null) req.reasoning_effort = cfg.ReasoningEffort;
		if (cfg.Temperature > 0.0) req.temperature = cfg.Temperature;
		if (maxTokensEffective > 0) req.max_tokens = maxTokensEffective;

		addUserMessage(input, imageUrl);

		req.messages = messageHistory;
		req.tools = toolCalling.getDescriptions();

		if (!pruneRequest(req)) return(null);
		return(provider.serializeRequest(req));
	}

	private OpenAI.Message makeUserMessage(String input) {
		String msg = (cfg.AutoEnv ? environment.getTimeStamp() : "") + input;
		return(makeMessage(OpenAI.ROLE_USER, msg, null));
	}

	private OpenAI.Message makeUserMessage(String input, String imageURL) {
		String msg = (cfg.AutoEnv ? environment.getTimeStamp() : "") + input;
		return(makeMessage(OpenAI.ROLE_USER, msg, imageURL));
	}

	private OpenAI.Message makeSystemMessage(String input) {
		return(makeMessage(OpenAI.ROLE_SYSTEM, input, null));
	}

	private OpenAI.Message makeToolMessage(String content, String id, String name) {
		OpenAI.Message msg = makeMessage(OpenAI.ROLE_TOOL, content, null);
		msg.tool_call_id = id;
		msg.name = name;
		return(msg);
	}

	private OpenAI.Message makeMessage(String role, String input, String imageURL) {
		OpenAI.Message msg = new OpenAI.Message();
		msg.role = role;

		if (imageURL == null) {
			// assign string directly
			msg.content = input;
		}
		else {
			// assign as list of content parts (image first based on vague doc preferences)
			List<OpenAI.ContentPart> contentParts = new ArrayList<OpenAI.ContentPart>();
			contentParts.add(OpenAI.ContentPart.imagePart(imageURL));
			contentParts.add(OpenAI.ContentPart.textPart(input));
			msg.content = contentParts;
		}
		
		return(msg);
	}

	// +--------------+
	// | pruneRequest |
	// +--------------+

	// this is a kind of ugly side-effect-y set of methods. We need the
	// full request to make judgments about token budget, but by changing
	// req.messages we change messageHistory as well. We'll just live with
	// this for now, and then forget we ever did it, and then get screwed
	// sometime in the future. Fun!
	//
	// TRUE return means all is well. FALSE means we couldn't gret small
	// enough to fit into our budget.

	private boolean pruneRequest(OpenAI.Request req) throws Exception {

		long tokenBudget = limits.getInputTokenBudget(maxTokensEffective);
		if (tokenBudget <= 0) return(true); // degenerate case, just bail
		
		long requestTokens = provider.countTokens(req);
		if (requestTokens <= tokenBudget) return(true);

		// 1. try to remove old tool calls --- this may not do much, but
		//    will help if e.g., we've been writing large files
		
		log.info(String.format("Request too large 1: %d, limit %d)", requestTokens, tokenBudget));
		boolean prunedSome = pruneToolRequests(req);

		if (prunedSome) requestTokens = provider.countTokens(req);
		if (requestTokens <= tokenBudget) return(true);

		// 2. try to prune old tool responses, leaving the last instance of every tool
		
		log.info(String.format("Request too large 2: %d, limit %d)", requestTokens, tokenBudget));
		prunedSome = pruneToolResponses(req);

		if (prunedSome) requestTokens = provider.countTokens(req);
		if (requestTokens <= tokenBudget) return(true);

		// 3. try to prune in-flight reasoning content. This can have negative impacts but
		// can net significant reductions, even for in-flight turns

		log.info(String.format("Request too large 3: %d, limit %d)", requestTokens, tokenBudget));
		prunedSome = pruneReasoning();

		if (prunedSome) requestTokens = provider.countTokens(req);
		if (requestTokens <= tokenBudget) return(true);
		
		// Sad, nothing more to do.....
		
		log.warning(String.format("Unable to prune history below context limit: %d,%d",
								  requestTokens, tokenBudget));

		return(false);
	}

	// for all past tool requests in messages history with arguments larger than a given size,
	// replace with an empty object. Harder to "prune" this leaving some trace because it has
	// to remain json; this is a good easy approach.

	private boolean pruneToolRequests(OpenAI.Request req) {

		boolean prunedSome = false;
		
		for (int i = 0; i < req.messages.size(); ++i) {
			
			OpenAI.Message thisMsg = req.messages.get(i);
			if (!thisMsg.role.equals(OpenAI.ROLE_ASST)) continue;
			if (thisMsg.tool_calls == null || thisMsg.tool_calls.size() == 0) continue;
			
			for (OpenAI.ToolCall toolCall : thisMsg.tool_calls) {
				
				String args = toolCall.function.arguments;
				if (args != null && args.length() > cfg.PruneTruncationLength) {
					toolCall.function.arguments = "{}";
					prunedSome = true;
				}
			}
		}

		return(prunedSome);
	}

	// try to prune all but the last response for every tool

	private final static String PRUNE_MARKER = "...PRUNED";
	
	private boolean pruneToolResponses(OpenAI.Request req) {

		boolean prunedSome = false;
		int realMaxLength = cfg.PruneTruncationLength + PRUNE_MARKER.length();
		Set<String> seen = new HashSet<String>();
		
		for (int i = req.messages.size() - 1; i >= 0; --i) {
			
			OpenAI.Message thisMsg = req.messages.get(i);
			if (!thisMsg.role.equals(OpenAI.ROLE_TOOL)) continue;

			if (seen.contains(thisMsg.name)) {
				// seen it before ... maybe prune
				String content = thisMsg.getContentText();

				if (content != null && !content.endsWith(PRUNE_MARKER) && content.length() > realMaxLength) {

					thisMsg.content = content.substring(0, cfg.PruneTruncationLength) + PRUNE_MARKER;
					prunedSome = true;
				}
			}
			else {
				// first time, just remember it
				seen.add(thisMsg.name);
			}
		}

		return(prunedSome);
		
	}

	// remove reasoning_effort from all messages. This is done on purpose on "stop"
	// content and as-needed in pruneRequest. Acts directly on the messages array,
	// which again is weird. Simple prune forward nuking it all. ;)
	
	private boolean pruneReasoning() {

		long cchPruned = 0;
		
		for (int i = 0; i < messageHistory.size(); ++i) {
			
			OpenAI.Message thisMsg = messageHistory.get(i);
			String reasoning = thisMsg.getReasoning();
			if (!Easy.nullOrEmpty(reasoning)) {
				cchPruned += reasoning.length();
				thisMsg.reasoning_content = null;
				thisMsg.reasoning = null;
				thisMsg.reasoning_details = null;
			}
		}

		log.info(String.format("Pruned %d characters of reasoning content", cchPruned));
		return(cchPruned > 0);
	}

	// +----------------------+
	// | tryIncreaseMaxTokens |
	// +----------------------+

	private boolean tryIncreaseMaxTokens() {
		
		if (maxTokensEffective == 0) return(false);

		long ceiling = limits.getContextSize() / cfg.MaxTokensCeilingDivisor;
		if (maxTokensEffective >= ceiling) return(false);
		
		long newMaxTokens = maxTokensEffective + cfg.MaxTokens;

		maxTokensEffective = (newMaxTokens > ceiling ? ceiling : newMaxTokens);
		return(true);
	}

	// +------------+
	// | Entrypoint |
	// +------------+
	
	public static void main(String[] args) throws Exception {

		Scanner scanner = null;
		Conversation conversation = null;

		try {
			
			Config cfg = Config.fromJson(Easy.stringFromFile(args[0]));
			conversation = new Conversation(cfg);

			if (args.length >= 3 && args[1].equalsIgnoreCase("summarize")) {
				String input = args[2];
				boolean compact = (args.length >= 4 ? Boolean.parseBoolean(args[3]) : false);
				System.out.println(conversation.summarize(input, compact));
				return;
			}

			if (args.length >= 3 && args[1].equalsIgnoreCase("ask")) {
				String input = args[2];
				String image = (args.length >= 4 ? args[3] : null);
				System.out.println(conversation.prompt(input, image));
				return;
			}
		
			System.out.println("Use 'exit' to exit, 'reset' to reset conversation, 'dump' for history...");
			scanner = new Scanner(System.in);

			boolean quit = false;
			while (!quit) {
				
				System.out.print("\n> ");
				String prompt = scanner.nextLine();
				if (prompt == null) continue;

				String lower = prompt.trim().toLowerCase();
				String response = "";

				switch (lower) {
					case "":
						break;
						
					case "exit":
					case "quit":
						quit = true;
						break;

					case "reset":
						conversation.reset();
						response = "converation reset";
						break;

					case "dump":
						response = conversation.toString();
						Easy.stringToFile("/tmp/conversation.dump", response);
						break;

					case "limits":
						response = conversation.limits.toString();
						break;

					default:
						// use "prompt" instead of "lower" bc of trim, lazy
						if (prompt.startsWith("token ")) {
							response = estimateTokens(conversation, prompt.substring(6).trim());
						}
						else {
							response = conversation.prompt(prompt);
						}
						break;
				}
				
				System.out.println(response);
			}
		}
		finally {
			if (scanner != null) scanner.close();
			if (conversation != null) conversation.close();
		}
	}

	private static String estimateTokens(Conversation conversation, String input) throws Exception {
		String realInput = (input.startsWith("@")
							? Easy.stringFromResource(input.substring(1))
							: (input.startsWith("#")
							   ? Easy.stringFromFile(input.substring(1))
							   : input));
		
		return(String.format("Raw tokens (not templated): %d",
							 conversation.limits.countTokens(realInput)));
	}

	// +-------+
	// | Debug |
	// +-------+

	@Override
	public String toString() {
		
		StringBuilder sb = new StringBuilder();

		sb.append("===== CONFIG\n");
		sb.append(utils.getGson().toJson(cfg));
		sb.append("\n===== TOOLS\n");
		sb.append(utils.getGson().toJson(toolCalling.getDescriptions()));
		sb.append("\n===== MESSAGE HISTORY\n");

		for (OpenAI.Message msg : messageHistory) {
			sb.append(utils.getGson().toJson(msg));
			sb.append("-----\n");
		}

		return(sb.toString());
	}

	private Path getVerboseLogPath() {
		
		if (cfg.VerboseLogPath == null) return(null);

		try {
			Path basePath = Paths.get(cfg.VerboseLogPath);
			Files.createDirectories(basePath);

			DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
			String timestamp = LocalDateTime.now().format(formatter);

			Path logPath = basePath.resolve(timestamp);
			int i = 0;
			while (Files.exists(logPath)) {
				logPath = basePath.resolve(String.format("%s_%d", timestamp, ++i));
			}

			Files.createDirectories(logPath);
			return(logPath);
		}
		catch (Exception e) {
			log.severe(Easy.exMsg(e, "getVerboseLogPath", true));
			return(null);
		}
	}
	
	private void maybeVerboseLog(Path verboseLogPath, int turnIndex,
								 String requestJson, String responseJson,
								 String stopReason) {
		
		if (cfg.VerboseLogPath == null || verboseLogPath == null) return;
		
		try {
			String fileName = String.format("%03d-%s.json", turnIndex, stopReason);
			Path path = verboseLogPath.resolve(fileName);

			String fullJson =
				"{\n\t\"request\": " + requestJson +
				",\n\t\"response\": " + responseJson +
				"\n}";
				
			Easy.stringToFile(path.toString(), fullJson);
		}
		catch (Exception e) {
			log.warning(Easy.exMsg(e, "maybeVerboseLog", false));
		}
	}
	
	// +---------+
	// | Members |
	// +---------+

	private Config cfg;
	private Environment environment;
	private Utility utils;
	private ToolCalling toolCalling;
	private List<OpenAI.Message> messageHistory;
	private long maxTokensEffective;

	private ModelProvider provider;
	private ModelLimits limits;

	private Path verboseLogPath;

	private static final String CONTENT_TRUNCATED = "[TRUNCATED] ";
	private static final String CONTENT_FILTERED = "[FILTERED] ";
	
	private final static Logger log = Logger.getLogger(Conversation.class.getName());
}
