//
// HEALTHBOTTEST.JAVA
//

package com.shutdownhook.colossus;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import static org.junit.Assert.*;

public class HealthBotTest
{
	// +------------------------+
	// | ScriptTool Config Tests |
	// +------------------------+

	@Test
	public void testScriptToolConfigDefaults() throws Exception {
		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = null;

		HealthBot.ScriptTool.Config cfg =
			ToolCalling.loadConfig(tc, HealthBot.ScriptTool.Config.class);

		assertNotNull(cfg);
		assertEquals("/home/healthbot/bin/health-sh", cfg.ScriptPath);
	}

	@Test
	public void testScriptToolConfigCustomPath() throws Exception {
		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = new JsonObject();
		tc.Config.addProperty("ScriptPath", "/usr/local/bin/custom-health");

		HealthBot.ScriptTool.Config cfg =
			ToolCalling.loadConfig(tc, HealthBot.ScriptTool.Config.class);

		assertEquals("/usr/local/bin/custom-health", cfg.ScriptPath);
	}

	// +-------------------------------+
	// | ScriptTool Validation Tests   |
	// +-------------------------------+

	@Test(expected = Exception.class)
	public void testScriptToolExecuteNullCommand() throws Exception {
		HealthBot.ScriptTool tool = new HealthBot.ScriptTool();
		JsonObject args = new JsonObject();
		// no "command" field at all
		tool.execute(args, null);
	}

	@Test(expected = Exception.class)
	public void testScriptToolExecuteEmptyCommand() throws Exception {
		HealthBot.ScriptTool tool = new HealthBot.ScriptTool();
		JsonObject args = new JsonObject();
		args.addProperty("command", "");
		tool.execute(args, null);
	}

	// +----------------------+
	// | RootTool Config Tests |
	// +----------------------+

	@Test
	public void testRootToolConfigDefaults() throws Exception {
		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = null;

		HealthBot.RootTool.Config cfg =
			ToolCalling.loadConfig(tc, HealthBot.RootTool.Config.class);

		assertNotNull(cfg);
		assertEquals("/home/healthbot/bin/health-root", cfg.ScriptPath);
		assertEquals("/home/healthbot/root-commands.csv", cfg.CommandsPath);
	}

	@Test
	public void testRootToolConfigCustomPaths() throws Exception {
		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = new JsonObject();
		tc.Config.addProperty("ScriptPath", "/opt/health-root");
		tc.Config.addProperty("CommandsPath", "/opt/commands.csv");

		HealthBot.RootTool.Config cfg =
			ToolCalling.loadConfig(tc, HealthBot.RootTool.Config.class);

		assertEquals("/opt/health-root", cfg.ScriptPath);
		assertEquals("/opt/commands.csv", cfg.CommandsPath);
	}

	// +--------------------------------------+
	// | RootTool Initialize + CSV Parsing    |
	// +--------------------------------------+

	private HealthBot.RootTool initRootToolWithCsv(String csvContent) throws Exception {

		File tmpCsv = File.createTempFile("healthbot-test-", ".csv");
		tmpCsv.deleteOnExit();
		Files.writeString(tmpCsv.toPath(), csvContent);

		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = new JsonObject();
		tc.Config.addProperty("CommandsPath", tmpCsv.getAbsolutePath());

		HealthBot.RootTool tool = new HealthBot.RootTool();
		JsonObject desc = tool.initialize(tc, null);

		assertNotNull(desc);
		return tool;
	}

	@Test
	public void testRootToolInitializeBasicCsv() throws Exception {
		initRootToolWithCsv("disk-usage,df -h\nmemory,free -m\n");
	}

	@Test
	public void testRootToolInitializeSkipsComments() throws Exception {
		// Comments and valid lines both present; should not throw
		initRootToolWithCsv("# This is a comment\ndisk-usage,df -h\n# Another comment\nmemory,free -m\n");
	}

	@Test
	public void testRootToolInitializeSkipsBogusLines() throws Exception {
		// A line with no comma should be skipped (bogus), not cause failure
		initRootToolWithCsv("disk-usage,df -h\nbogus line with spaces\nmemory,free -m\n");
	}

	@Test
	public void testRootToolInitializeEmptyCsv() throws Exception {
		// Empty file = no labels, should still produce valid tool description
		initRootToolWithCsv("");
	}

	@Test
	public void testRootToolToolDescriptionHasFunction() throws Exception {
		File tmpCsv = File.createTempFile("healthbot-test-", ".csv");
		tmpCsv.deleteOnExit();
		Files.writeString(tmpCsv.toPath(), "disk-usage,df -h\nmemory,free -m\n");

		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = new JsonObject();
		tc.Config.addProperty("CommandsPath", tmpCsv.getAbsolutePath());

		HealthBot.RootTool tool = new HealthBot.RootTool();
		JsonObject desc = tool.initialize(tc, null);

		// Verify the tool description structure
		assertTrue(desc.has("function"));
		JsonObject func = desc.getAsJsonObject("function");
		assertTrue(func.has("name"));
		assertTrue(func.has("description"));
		assertTrue(func.has("parameters"));

		// The labels should appear somewhere in the tool description (enum or description text)
		String descJson = desc.toString();
		assertTrue("Tool description should reference disk-usage", descJson.contains("disk-usage"));
		assertTrue("Tool description should reference memory", descJson.contains("memory"));
	}

	@Test
	public void testRootToolToolDescriptionEnumContainsLabels() throws Exception {
		File tmpCsv = File.createTempFile("healthbot-test-", ".csv");
		tmpCsv.deleteOnExit();
		Files.writeString(tmpCsv.toPath(), "check-disk,df -h\ncheck-mem,free -m\n");

		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Config = new JsonObject();
		tc.Config.addProperty("CommandsPath", tmpCsv.getAbsolutePath());

		HealthBot.RootTool tool = new HealthBot.RootTool();
		JsonObject desc = tool.initialize(tc, null);

		// Navigate to the enum array in parameters.properties.label.enum
		JsonObject params = desc.getAsJsonObject("function")
			.getAsJsonObject("parameters")
			.getAsJsonObject("properties")
			.getAsJsonObject("label");

		assertTrue(params.has("enum"));
		String enumStr = params.getAsJsonArray("enum").toString();
		assertTrue(enumStr.contains("check-disk"));
		assertTrue(enumStr.contains("check-mem"));
	}

	@Test
	public void testRootToolNameOverride() throws Exception {
		File tmpCsv = File.createTempFile("healthbot-test-", ".csv");
		tmpCsv.deleteOnExit();
		Files.writeString(tmpCsv.toPath(), "disk-usage,df -h\n");

		ToolCalling.ToolClass tc = new ToolCalling.ToolClass();
		tc.Name = "my_custom_root_tool";
		tc.Config = new JsonObject();
		tc.Config.addProperty("CommandsPath", tmpCsv.getAbsolutePath());

		HealthBot.RootTool tool = new HealthBot.RootTool();
		JsonObject desc = tool.initialize(tc, null);

		assertEquals("my_custom_root_tool",
			desc.getAsJsonObject("function").get("name").getAsString());
	}

	// +-----------------------------+
	// | RootTool Validation Tests   |
	// +-----------------------------+

	@Test(expected = Exception.class)
	public void testRootToolExecuteNullLabel() throws Exception {
		HealthBot.RootTool tool = initRootToolWithCsv("disk-usage,df -h\n");
		JsonObject args = new JsonObject();
		tool.execute(args, null);
	}

	@Test(expected = Exception.class)
	public void testRootToolExecuteEmptyLabel() throws Exception {
		HealthBot.RootTool tool = initRootToolWithCsv("disk-usage,df -h\n");
		JsonObject args = new JsonObject();
		args.addProperty("label", "");
		tool.execute(args, null);
	}

	@Test(expected = Exception.class)
	public void testRootToolExecuteInvalidLabel() throws Exception {
		HealthBot.RootTool tool = initRootToolWithCsv("disk-usage,df -h\nmemory,free -m\n");
		JsonObject args = new JsonObject();
		args.addProperty("label", "not-a-real-label");
		tool.execute(args, null);
	}

	@Test
	public void testRootToolExecuteInvalidLabelMessage() throws Exception {
		HealthBot.RootTool tool = initRootToolWithCsv("disk-usage,df -h\n");
		JsonObject args = new JsonObject();
		args.addProperty("label", "hacker-cmd");
		try {
			tool.execute(args, null);
			fail("Should have thrown");
		} catch (Exception e) {
			assertTrue(e.getMessage().contains("invalid"));
			assertTrue(e.getMessage().contains("label"));
		}
	}

	// +-------------------------------+
	// | RootTool CSV Edge Cases       |
	// +-------------------------------+

	@Test
	public void testRootToolCsvWithSpecialCharsInCommand() throws Exception {
		// Command descriptions may contain double quotes
		HealthBot.RootTool tool = initRootToolWithCsv("check-logs,grep \"error\" /var/log/syslog\n");

		// Should initialize without error; the label should be valid
		JsonObject args = new JsonObject();
		args.addProperty("label", "check-logs");
		try {
			// Will fail because conversation is null, but should NOT fail on label validation
			tool.execute(args, null);
			fail("Should have thrown due to null conversation");
		} catch (NullPointerException e) {
			// Expected: passed label validation, then NPE on conversation.getUtils()
		}
	}

	@Test
	public void testRootToolLabelRegexValidation() throws Exception {
		// Labels with invalid characters should be skipped
		HealthBot.RootTool tool = initRootToolWithCsv(
			"valid-label,echo ok\n" +
			"also_valid123,echo ok\n" +
			"bad label with spaces,echo bad\n" +
			"bad;semicolon,echo bad\n"
		);

		// valid-label should work
		JsonObject args = new JsonObject();
		args.addProperty("label", "valid-label");
		try {
			tool.execute(args, null);
			fail("Should have thrown due to null conversation");
		} catch (NullPointerException e) {
			// passed validation
		}

		// bad label should be rejected
		args = new JsonObject();
		args.addProperty("label", "bad label with spaces");
		try {
			tool.execute(args, null);
			fail("Should have thrown invalid label");
		} catch (Exception e) {
			assertTrue(e.getMessage().contains("invalid"));
		}

		// bad;semicolon should be rejected
		args = new JsonObject();
		args.addProperty("label", "bad;semicolon");
		try {
			tool.execute(args, null);
			fail("Should have thrown invalid label");
		} catch (Exception e) {
			assertTrue(e.getMessage().contains("invalid"));
		}
	}

	@Test
	public void testRootToolCsvLineWithOnlyLabel() throws Exception {
		// A line with just a label and no comma: "justlabel" - split gives 1 field, should skip
		HealthBot.RootTool tool = initRootToolWithCsv("justlabel\nvalid-label,echo ok\n");

		JsonObject args = new JsonObject();
		args.addProperty("label", "justlabel");
		try {
			tool.execute(args, null);
			fail("Should have thrown invalid label");
		} catch (Exception e) {
			assertTrue(e.getMessage().contains("invalid"));
		}
	}
}
