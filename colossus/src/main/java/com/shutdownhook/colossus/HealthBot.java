/*
** HEALTHBOT.JAVA
**
** See shutdownhook/colossus/healthbot/* for docs and source of scripts
** called by this code. A server running these tools must have that stuff
** set up as well.
*/

package com.shutdownhook.colossus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import com.shutdownhook.toolbox.Easy;
import com.shutdownhook.toolbox.Template;

import com.shutdownhook.colossus.ToolCalling.Tool;
import com.shutdownhook.colossus.ToolCalling.ToolClass;
import com.shutdownhook.colossus.ToolCalling.ToolResponse;

public class HealthBot
{

	// +------------+
	// | ScriptTool |
	// +------------+

	// Note this will pass any command through; the script is hardened so that
	// this is reasonable to do --- the tool is just plumbing, all the real work
	// is in the script.
	
	public static class ScriptTool implements Tool
	{
		public static class Config
		{
			public String ScriptPath = "/home/healthbot/bin/health-sh";
			public int MaxOutputBytes = 30 * 1024;
		}

		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			this.cfg = ToolCalling.loadConfig(toolClass, Config.class);
			return(ToolCalling.getToolDescriptionFromSmartyPath(toolClass, "@health_script_tool.json"));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {

			String command = ToolCalling.getStringField(arguments, "command");
			if (Easy.nullOrEmpty(command)) throw new Exception("\"command\" parameter is required");

			return(run(conversation, cfg.MaxOutputBytes,
					   cfg.ScriptPath, command));
		}

		private Config cfg;
 	}

	// +----------+
	// | RootTool |
	// +----------+

	// Note this specifies what labels are available based on CommandsPath,
	
	public static class RootTool implements Tool
	{
		public static class Config
		{
			public String ScriptPath = "/home/healthbot/bin/health-root";
			public String CommandsPath = "/home/healthbot/root-commands.csv";
			public int MaxOutputBytes = 30 * 1024;
		}

		public JsonObject initialize(ToolClass toolClass, Conversation conversation) throws Exception {
			this.cfg = ToolCalling.loadConfig(toolClass, Config.class);
			return(getToolDescription(toolClass));
		}
		
		public ToolResponse execute(JsonObject arguments, Conversation conversation) throws Exception {

			String label = ToolCalling.getStringField(arguments, "label");
			if (Easy.nullOrEmpty(label)) throw new Exception("\"label\" parameter is required");
			if (!labels.contains(label)) throw new Exception("invalid \"label\" parameter");

			return(run(conversation, cfg.MaxOutputBytes,
					   "sudo", "-n", cfg.ScriptPath, label));
		}

		private JsonObject getToolDescription(ToolClass toolClass) throws Exception {

			this.labels = new HashSet<String>();
			StringBuilder sbLabels = new StringBuilder();
			StringBuilder sbDescriptions = new StringBuilder();
			
			List<String> lines = Files.readAllLines(Path.of(cfg.CommandsPath));
			for (int i = 0; i < lines.size(); ++i) {
				String line = lines.get(i);
				if (line.startsWith("#")) continue;
				String[] fields = line.split(",", 2);
				if (fields.length != 2 || !fields[0].matches("[A-Za-z0-9_-]+")) {
					log.warning(String.format("Bogus line found at index %d of %s; ignoring", i, cfg.CommandsPath));
					continue;
				}

				this.labels.add(fields[0]);
			
				if (sbLabels.length() > 0) sbLabels.append(",");
				sbLabels.append("\"").append(fields[0]).append("\"");

				if (sbDescriptions.length() > 0) sbDescriptions.append("; ");
				sbDescriptions.append("\"").append(fields[0]).append("\" runs \"")
					.append(fields[1].replace("\"", "\\\"")).append("\"");
				}

			Map<String,String> tokens = new HashMap<String,String>();
			tokens.put("LABELS", sbLabels.toString());
			tokens.put("DESCRIPTIONS", Utility.escapeJsonString(sbDescriptions.toString()));;
			
			Template tmpl = new Template(Easy.stringFromSmartyPath("@health_root_tool.json.tmpl"));
			String json = tmpl.render(tokens);

			return(ToolCalling.getToolDescriptionFromString(toolClass, json));
		}

		private Config cfg;
		private Set<String> labels;
 	}
	
	// +---------+
	// | Helpers |
	// +---------+
	
	private static ToolResponse run(Conversation conversation, int maxOutputBytes,
									String... command) throws Exception {

		Utility.ProcessOptions options = new Utility.ProcessOptions();
		options.CaptureErrorStream = true;
		options.MaxOutputBytes = maxOutputBytes;

		Utility.ProcessResult result = conversation.getUtils().runProcess(Arrays.asList(command), options);
		if (result.ExitCode == 0) return(ToolResponse.content(result.Output));

		String why = (result.ExitCode == 124 ? "script timed out" : "exit code " + result.ExitCode);
		return(ToolResponse.content(result.Output + "\n[" + why + "]"));
	}
	
	// +---------+
	// | Members |
	// +---------+

	private final static Logger log = Logger.getLogger(HealthBot.class.getName());
}

