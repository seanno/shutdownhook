//
// TOOLCALLING.JAVA
//

package com.shutdownhook.colossus;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonArray;;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import com.shutdownhook.toolbox.Easy;
import com.shutdownhook.toolbox.Exec;
import com.shutdownhook.toolbox.WebRequests;
import com.shutdownhook.toolbox.dep.BarCodes;

public class ToolCalling
{
	public static class ToolClass
	{
		public String ClassName; // fully-qualified class names, must implement ToolCalling.Tool
		public String Name; // if present, overrides default name
		public String Description; // if present, APPENDED to default description
		public JsonObject Config;

		public static ToolClass fromJson(String json) {
			return(new Gson().fromJson(json, ToolClass.class));
		}

		public String toJson() {
			return(new Gson().toJson(this));
		}

		public ToolClass clone() {
			return(fromJson(toJson())); // round trip for clean clone
		}
	}

	public ToolCalling(ToolClass[] toolClasses, Conversation conversation) throws Exception {
		this.toolClasses = toolClasses;
		this.conversation = conversation;
		initializeTools();
	}

	// +-----------------+
	// | initializeTools |
	// +-----------------+

	private void initializeTools() throws Exception {

		if (toolClasses == null || toolClasses.length == 0) return;

		toolDescriptions = new ArrayList<JsonObject>();
		tools = new HashMap<String,Tool>();
		
		for (ToolClass toolClass : toolClasses) {

			Class<?> c = Class.forName(toolClass.ClassName);
			Tool tool = (ToolCalling.Tool) c.getDeclaredConstructor().newInstance();
			JsonObject description = tool.initialize(toolClass, conversation);
			toolDescriptions.add(description);

			String name = description.getAsJsonObject("function").get("name").getAsString();
			tools.put(name, tool);
		}
	}

	// +-----------------+
	// | getDescriptions |
	// +-----------------+

	public List<JsonObject> getDescriptions() {
		return(toolDescriptions);
	}

	// +-------------+
	// | call(Async) |
	// +-------------+
	
	public CompletableFuture<ToolResponse> callAsync(String name, String arguments) {
		return(conversation.getUtils().getExec().runAsyncEx("ToolCalling.callAsync", new Exec.AsyncOperationEx() {
			public ToolResponse execute() throws Exception {
				return(call(name, arguments));
			}
			public ToolResponse exceptionResult(Exception e) {
				return(ToolResponse.content("An error occurred: " + e.getClass().getName()));
			}
		}));
	}

	public ToolResponse call(String name, String arguments) throws Exception {
		JsonObject jsonArgs = JsonParser.parseString(arguments).getAsJsonObject();
		return(tools.get(name).execute(jsonArgs, conversation));
	}
	
	// +------+
	// | find |
	// +------+

	public Tool find(String name) {
		return(tools.get(name));
	}

	// +----------------+
	// | Tool Interface |
	// +----------------+

	public static class ToolResponse
	{
		public String Content;
		public boolean Stop; // if true, content will be sent as an assistant message a la STOP

		public static ToolResponse content(String content) { return(contentHelper(content, false)); }
		public static ToolResponse stopContent(String content) { return(contentHelper(content, true)); }

		private static ToolResponse contentHelper(String content, boolean stop) {
			ToolResponse response = new ToolResponse();
			response.Content = content;
			response.Stop = stop;
			return(response);
		}
	}
	
	interface Tool {
		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception; // return tool description
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception;
	}

	// +----------------+
	// | WebSearch_Tool |
	// +----------------+

	// Uses the BRAVE API
	
	public static class WebSearch_Tool implements Tool
	{
		public static class Config
		{
			public Integer MaxResults = 12;
			public String ApiKeyHeader = "X-Subscription-Token";
			public String ApiKey_S = "#BRAVE_API_KEY";

			public String UrlPrefix =
				"https://api.search.brave.com/res/v1/web/search?extra_snippets=true&result_filter=web&search&q=";
		}

		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			this.cfg = ToolCalling.loadConfig(toolClass, Config.class);
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@websearch_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {

			String query = getStringField(arguments, "query");
			int max = getIntegerField(arguments, "max_results", cfg.MaxResults);

			String url = cfg.UrlPrefix + Easy.urlEncode(query);

			WebRequests.Params params = new WebRequests.Params();
			params.addHeader(cfg.ApiKeyHeader, Easy.smartyGetProperty(cfg.ApiKey_S));
			params.addHeader("Accept", "application/json");
			params.addHeader("Cache-Control", "no-cache");

			WebRequests.Response response = conversation.getUtils().getRequests().fetch(url, params);
			if (!response.successful()) return(ToolResponse.content(ToolCalling.makeWebErrorJson(response)));

			return(ToolResponse.content(makeResults(response, max)));
		}

		private String makeResults(WebRequests.Response response, int max) {

			//System.out.println(response.Body);
			
			JsonArray results = JsonParser
				.parseString(response.Body).getAsJsonObject()
				.get("web").getAsJsonObject()
				.get("results").getAsJsonArray();
			
			JsonArray transformed = new JsonArray();

			int count = (results.size() > max ? max : results.size());
			for (int i = 0; i < count; ++i) {
				
				JsonObject json = new JsonObject();
				transformed.add(json);

				JsonObject result = results.get(i).getAsJsonObject();
				json.add("url", result.get("url"));
				json.add("title", result.get("title"));

				StringBuilder sbContent = new StringBuilder();

				JsonElement desc = result.get("description");
				if (desc != null) sbContent.append(desc.getAsString());

				if (result.has("extra_snippets")) {
					JsonArray extra = result.get("extra_snippets").getAsJsonArray();
					for (int j = 0; j < extra.size(); ++j) {
						if (sbContent.length() > 0) sbContent.append("\n");
						sbContent.append(extra.get(j).getAsString());
					}
				}

				json.addProperty("content", sbContent.toString());
			}

			return(transformed.toString());
		}

		private Config cfg;
 	}

	// +-----------------+
	// | WebRequest_Tool |
	// +-----------------+

	public static class WebRequest_Tool implements Tool
	{
		public static class Config
		{
			public Integer MaxLength; // null means no truncation, bad idea
		}

		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			this.cfg = ToolCalling.loadConfig(toolClass, Config.class);
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@webrequest_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {

			String url = getStringField(arguments, "url");

			if (getBooleanField(arguments, "summarize", false)) {
				boolean compact = getBooleanField(arguments, "compact", false);
				return(ToolResponse.content(conversation.summarize(url, compact)));
			}

			String body = conversation.getUtils().simpleFetchUrlText(url);

			boolean truncated = false;
			int originalLength = body.length();

			if (cfg.MaxLength != null && originalLength > cfg.MaxLength) {
				body = body.substring(0, cfg.MaxLength);
				truncated = true;
			}

			JsonObject json = new JsonObject();
			json.addProperty("content", body);
			json.addProperty("truncated", truncated);
			json.addProperty("original_length", originalLength);

			return(ToolResponse.content(json.toString()));
		}

		private Config cfg;
 	}

	// +------------------+
	// | Environment_Tool |
	// +------------------+

	public static class Environment_Tool implements Tool
	{
		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@environment_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {
			return(ToolResponse.content(conversation.getEnv().getJson().toString()));
		}

		private DateTimeFormatter dtf;
 	}

	// +------------+
	// | Super_Tool |
	// +------------+

	public static class Super_Tool implements Tool
	{
		public static class Config
		{
			public String BasePath;
			public TextFiles.Config TextFiles = new TextFiles.Config();
			public CodeSandbox.Config CodeSandbox = new CodeSandbox.Config();
		}
		
		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			
			this.cfg = ToolCalling.loadConfig(toolClass, Config.class);
			this.cfg.TextFiles.BasePath = cfg.BasePath;
			this.cfg.CodeSandbox.BasePath = cfg.BasePath;
				
			this.txt = new TextFiles(this.cfg.TextFiles);
			this.code = new CodeSandbox(this.cfg.CodeSandbox);
			
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@super_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {

			String op = getStringField(arguments, "operation", "").toLowerCase();
			String path = getStringField(arguments, "path");

			if (Easy.nullOrEmpty(op)) return(ToolResponse.content("Error: cmd must be present"));

			if (Easy.nullOrEmpty(path)) {
				if ("list".equals(op)) path = ".";
				if (!"run".equals(op) && Easy.nullOrEmpty(path)) {
					return(ToolResponse.content("Error: path must be present"));
				}
			}

			switch (op) {
				case "list":
					int max = getIntegerField(arguments, "max_files", 0);
					List<TextFiles.FileInfo> infos = txt.listFileInfos(path, max);
					return(ToolResponse.content(conversation.getUtils().getCompactGson().toJson(infos)));

				case "summarize":
					boolean compact = getBooleanField(arguments, "compact", false);
					return(ToolResponse.content(conversation.summarize("file://" + path, compact)));

				case "read":
					int ichStart = getIntegerField(arguments, "start_index", 0);
					int cch = getIntegerField(arguments, "read_length", 0);
					TextFiles.ReadInfo info = txt.read(path, ichStart, cch);
					return(ToolResponse.content(conversation.getUtils().getCompactGson().toJson(info)));

				case "grep":
					String regex = getStringField(arguments, "regex");
					boolean caseInsensitive = getBooleanField(arguments, "case_insensitive", false);
					return(ToolResponse.content(txt.grep(path, regex, caseInsensitive)));

				case "write":
					String contentsWrite = getStringField(arguments, "contents");
					TextFiles.WriteInfo infoWrite = txt.put(path, contentsWrite);
					return(ToolResponse.content(conversation.getUtils().getCompactGson().toJson(infoWrite)));

				case "append":
					String contentsAppend = getStringField(arguments, "contents");
					TextFiles.WriteInfo infoAppend = txt.append(path, contentsAppend);
					return(ToolResponse.content(conversation.getUtils().getCompactGson().toJson(infoAppend)));

				case "download":
					String url = getStringField(arguments, "url");
					if (Easy.nullOrEmpty(url)) return(ToolResponse.content("Error: url must be present"));

					boolean extractText = getBooleanField(arguments, "extract_text", true);
					long cchDownloaded = txt.download(path, url, extractText, conversation.getUtils().getRequests());
					return(ToolResponse.content(String.format("{ \"Length\": %d }", cchDownloaded)));

				case "run":
					String cmd = getStringField(arguments, "cmd");
					if (Easy.nullOrEmpty(cmd)) return(ToolResponse.content("Error: cmd must be present"));
					return(ToolResponse.content(code.run(cmd)));

				case "qr":
					String input = getStringField(arguments, "input");
					if (Easy.nullOrEmpty(input)) return(ToolResponse.content("Error: input must be present"));
					String svg = BarCodes.qrSvgForString(input);
					TextFiles.WriteInfo infoQR = txt.put(path, svg);
					return(ToolResponse.content(conversation.getUtils().getCompactGson().toJson(infoQR)));

				default:
					return(ToolResponse.content("Error: Unknown super_tool operation " + op));
			}
		}

		private Config cfg;
		private TextFiles txt;
		private CodeSandbox code;
 	}

	// +---------------+
	// | SubAgent_Tool |
	// +---------------+

	public static class SubAgent_Tool implements Tool
	{
		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			mergeConfigOverrides(toolClass, conversation);
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@subagent_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {
			Conversation subConvo = null;
			try {
				subConvo = new Conversation(cfg);
				return(ToolResponse.content(subConvo.prompt(getStringField(arguments, "prompt"))));
			}
			finally {
				Easy.safeClose(subConvo);
			}
		}

		private void mergeConfigOverrides(ToolClass toolClass, Conversation conversation) {

			JsonObject base = JsonParser.parseString(conversation.getConfig().toJson()).getAsJsonObject();
			for (String key : toolClass.Config.keySet()) base.add(key, toolClass.Config.get(key));
			this.cfg = Conversation.Config.fromJson(base.toString());
		}

		private Conversation.Config cfg;
 	}

	// +---------+
	// | Helpers |
	// +---------+

	public static JsonObject getToolDescriptionFromSmartyPath(ToolClass toolClass, String path) throws Exception {
		String json = Easy.stringFromSmartyPath(path);
		return(getToolDescriptionFromString(toolClass, json));
	}

	public static JsonObject getToolDescriptionFromString(ToolClass toolClass, String json) throws Exception {

		JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
		JsonObject jsonFunc = jsonObj.get("function").getAsJsonObject();

		if (toolClass.Name != null) jsonFunc.addProperty("name", toolClass.Name);
		
		if (toolClass.Description != null) {
			String baseDescription = jsonObj.get("function").getAsJsonObject().get("description").getAsString();
			jsonFunc.addProperty("description", baseDescription + "\n" + toolClass.Description);
		}

		return(jsonObj);
	}

	public static <T> T loadConfig(ToolClass toolClass, Class<T> type) throws Exception {
		return(toolClass.Config == null ? type.getDeclaredConstructor().newInstance()
			   : new Gson().fromJson(toolClass.Config.toString(), type));
	}
	
	public static String makeWebErrorJson(WebRequests.Response response) {
		JsonObject err = new JsonObject();
		err.addProperty("result", "ERROR");
		err.addProperty("http_status", response.Status);
		err.addProperty("http_status_text", response.StatusText);
		if (response.Ex != null) err.addProperty("exception", response.Ex.toString());
		return(new Gson().toJson(err));
	}

	public static String getStringField(JsonObject json, String field) {
		return(getStringField(json, field, null));
	}
	
	public static String getStringField(JsonObject json, String field, String defaultVal) {
		JsonElement child = json.get(field);
		if (child == null) return(defaultVal);
		return(child.getAsString());
	}

	public static int getIntegerField(JsonObject json, String field) {
		return(getIntegerField(json, field ,0));
	}
	
	public static int getIntegerField(JsonObject json, String field, int defaultVal) {
		JsonElement child = json.get(field);
		if (child == null) return(defaultVal);
		return(child.getAsInt());
	}

	public static boolean getBooleanField(JsonObject json, String field) {
		return(getBooleanField(json, field, false));
	}
	
	public static boolean getBooleanField(JsonObject json, String field, boolean defaultVal) {
		JsonElement child = json.get(field);
		if (child == null) return(defaultVal);
		return(child.getAsBoolean());
	}

	// +---------+
	// | Members |
	// +---------+

	public ToolClass[] toolClasses;
	public List<JsonObject> toolDescriptions;
	public Map<String,Tool> tools;
	public Conversation conversation;
	
	private final static Logger log = Logger.getLogger(ToolCalling.class.getName());
}
