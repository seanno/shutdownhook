/*
** Read about this code at http://shutdownhook.com
** MIT license details at https://github.com/seanno/shutdownhook/blob/main/LICENSE
*/

package com.shutdownhook.trials;

import java.io.Closeable;
import java.util.*;
import java.util.logging.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.shutdownhook.toolbox.WebRequests;
import com.shutdownhook.trials.ClinicalTrialsTypes.*;

public class ClinicalTrialsSearch implements Closeable
{
	// API v2 docs at https://clinicaltrials.gov/data-api/api
	private final static String BASE_QUERY_URL =
		"https://clinicaltrials.gov/api/v2/studies";

	private final static String TRIAL_URL_FMT =
		"https://clinicaltrials.gov/study/%s";

	// +--------------------+
	// | Query and Response |
	// +--------------------+

	public static class Query
	{
		public List<String> Conditions = new ArrayList<String>();
		public Integer AgeYears;
		public LegacyGender Gender = LegacyGender.U;
		public String Country;
		public StateProvince StateProvince;

		public void setGender(String input) {
			LegacyGender lg = LegacyGender.find(input);
			if (lg != null) Gender = lg;
		}

		public void setCountry(String input) {
			Country = null;
			String cleanInput = (input != null && input.length() > 2 ? input.substring(0,2) : input);
			for (Locale loc : Locale.getAvailableLocales()) {
				String locCountry = loc.getCountry();
				if (locCountry.length() == 0) continue;
				if (locCountry.length() > 2) locCountry = locCountry.substring(0,2);

				if (cleanInput.equalsIgnoreCase(locCountry) ||
					cleanInput.equalsIgnoreCase(loc.getDisplayCountry())) {
					Country = locCountry;
					return;
				}
			}
		}

		public void setStateProvince(String input) {
			StateProvince = StateProvince.find(input);
		}

	}

	public static class Trial
	{
		public String NCTNumber;
		public String Title;
		public String Acronym;
		public String Status;
		public String[] Conditions;
		public String[] Interventions;
		public String[] Locations;
		public String Url;
	}

	// +----------------------+
	// | ClinicalTrialsSearch |
	// +----------------------+

	public ClinicalTrialsSearch(WebRequests.Config wrConfig) throws Exception {
		requests = new WebRequests(wrConfig);
	}

	public void close() {
		requests.close();
	}

	public List<Trial> search(Query query) throws Exception {

		WebRequests.Params params = makeQueryParams(query);
		params.setAccept("application/json");

		WebRequests.Response response = requests.fetch(BASE_QUERY_URL, params);

		if (!response.successful()) {

			if (response.Status == 404) {
				return(new ArrayList<Trial>());
			}

			String msg = String.format("Error calling clinicaltrials.gov (%d: %s)",
									   response.Status, response.StatusText);

			throw new Exception(msg, response.Ex);
		}

		return(parseQueryResponse(response.Body));
	}

	private List<Trial> parseQueryResponse(String json) {

		List<Trial> trials = new ArrayList<Trial>();

		JsonObject root = JsonParser.parseString(json).getAsJsonObject();
		JsonArray studies = root.getAsJsonArray("studies");
		if (studies == null) return(trials);

		for (JsonElement studyElem : studies) {

			JsonObject study = studyElem.getAsJsonObject();
			JsonObject protocol = study.getAsJsonObject("protocolSection");
			if (protocol == null) continue;

			Trial trial = new Trial();
			trials.add(trial);

			// identification
			JsonObject idMod = protocol.getAsJsonObject("identificationModule");
			if (idMod != null) {
				trial.NCTNumber = jsonString(idMod, "nctId");
				trial.Title = jsonString(idMod, "briefTitle");
				trial.Acronym = jsonString(idMod, "acronym");
			}

			// status
			JsonObject statusMod = protocol.getAsJsonObject("statusModule");
			if (statusMod != null) {
				trial.Status = jsonString(statusMod, "overallStatus");
			}

			// conditions
			JsonObject condMod = protocol.getAsJsonObject("conditionsModule");
			if (condMod != null) {
				trial.Conditions = jsonStringArray(condMod, "conditions");
			}

			// interventions
			JsonObject armsMod = protocol.getAsJsonObject("armsInterventionsModule");
			if (armsMod != null) {
				JsonArray interventions = armsMod.getAsJsonArray("interventions");
				if (interventions != null) {
					List<String> names = new ArrayList<String>();
					for (JsonElement ie : interventions) {
						JsonObject interv = ie.getAsJsonObject();
						String type = jsonString(interv, "type");
						String name = jsonString(interv, "name");
						if (type != null && name != null) {
							names.add(type + ": " + name);
						} else if (name != null) {
							names.add(name);
						}
					}
					if (names.size() > 0) {
						trial.Interventions = names.toArray(new String[names.size()]);
					}
				}
			}

			// locations
			JsonObject contactsMod = protocol.getAsJsonObject("contactsLocationsModule");
			if (contactsMod != null) {
				JsonArray locations = contactsMod.getAsJsonArray("locations");
				if (locations != null) {
					List<String> locs = new ArrayList<String>();
					for (JsonElement le : locations) {
						JsonObject loc = le.getAsJsonObject();
						StringBuilder sb = new StringBuilder();
						String facility = jsonString(loc, "facility");
						String city = jsonString(loc, "city");
						String state = jsonString(loc, "state");
						String country = jsonString(loc, "country");
						if (facility != null) sb.append(facility);
						if (city != null) { if (sb.length() > 0) sb.append(", "); sb.append(city); }
						if (state != null) { if (sb.length() > 0) sb.append(", "); sb.append(state); }
						if (country != null) { if (sb.length() > 0) sb.append(", "); sb.append(country); }
						if (sb.length() > 0) locs.add(sb.toString());
					}
					if (locs.size() > 0) {
						trial.Locations = locs.toArray(new String[locs.size()]);
					}
				}
			}

			// URL
			if (trial.NCTNumber != null) {
				trial.Url = String.format(TRIAL_URL_FMT, trial.NCTNumber);
			}
		}

		return(trials);
	}

	private static String jsonString(JsonObject obj, String key) {
		JsonElement e = obj.get(key);
		return(e != null && !e.isJsonNull() ? e.getAsString() : null);
	}

	private static String[] jsonStringArray(JsonObject obj, String key) {
		JsonArray arr = obj.getAsJsonArray(key);
		if (arr == null || arr.size() == 0) return(null);
		String[] result = new String[arr.size()];
		for (int i = 0; i < arr.size(); ++i) result[i] = arr.get(i).getAsString();
		return(result);
	}

	private WebRequests.Params makeQueryParams(Query query) {

		WebRequests.Params params = new WebRequests.Params();

		params.addQueryParam("pageSize", "50");

		// hardcodes Recruiting / Not Yet Recruiting / Enrolling by Invitation
		params.addQueryParam("filter.overallStatus",
			"RECRUITING|NOT_YET_RECRUITING|ENROLLING_BY_INVITATION");

		if (query.Conditions.size() > 0) {
			StringBuilder sb = new StringBuilder();
			for (String condition : query.Conditions) {
				if (sb.length() > 0) sb.append(",");
				sb.append(condition);
			}
			params.addQueryParam("query.cond", sb.toString());
		}

		// age and gender use aggFilters
		List<String> aggFilters = new ArrayList<String>();

		if (query.AgeYears != null) {
			if (query.AgeYears < 18) {
				aggFilters.add("ages:child");
			} else if (query.AgeYears >= 65) {
				aggFilters.add("ages:older");
			} else {
				aggFilters.add("ages:adult");
			}
		}

		if (query.Gender != null) {
			if (query.Gender.equals(LegacyGender.M)) aggFilters.add("sex:m");
			if (query.Gender.equals(LegacyGender.F)) aggFilters.add("sex:f");
		}

		if (aggFilters.size() > 0) {
			StringBuilder sb = new StringBuilder();
			for (String f : aggFilters) {
				if (sb.length() > 0) sb.append(",");
				sb.append(f);
			}
			params.addQueryParam("aggFilters", sb.toString());
		}

		// location filtering via query.locn (free text location search)
		if (query.Country != null) {
			StringBuilder locn = new StringBuilder();
			// resolve country code to display name for the API
			for (Locale loc : Locale.getAvailableLocales()) {
				if (loc.getCountry().equalsIgnoreCase(query.Country)) {
					locn.append(loc.getDisplayCountry(Locale.ENGLISH));
					break;
				}
			}
			if (locn.length() == 0) locn.append(query.Country);

			if (query.StateProvince != null &&
				(query.Country.equals("US") || query.Country.equals("CA"))) {
				locn.append(" ").append(query.StateProvince.getDisplayName());
			}

			params.addQueryParam("query.locn", locn.toString());
		}

		return(params);
	}

	public static void main(String[] args) throws Exception {

		if (args.length == 0) {
			System.out.println("Usage: java ClinicalTrialsSearch OPTION [OPTION] ...");
			System.out.println("       Options are NAME=VALUE");
			System.out.println("       NAME = condition,age,gender,country,state");
			return;
		}

		Query query = new Query();
		for (int i = 0; i < args.length; ++i) {
			String[] nv = args[i].split("=");
			switch (nv[0]) {
			    case "condition": query.Conditions.add(nv[1]); break;
			    case "age": query.AgeYears = Integer.parseInt(nv[1]); break;
			    case "gender": query.setGender(nv[1]); break;
			    case "country": query.setCountry(nv[1]); break;
			    case "state": query.setStateProvince(nv[1]); break;
			}
		}

		WebRequests.Config cfg = new WebRequests.Config();
		ClinicalTrialsSearch search = null;

		try {
			search = new ClinicalTrialsSearch(cfg);
			List<Trial> trials = search.search(query);

			for (Trial trial : trials) {
				System.out.println(trial.Url);
				System.out.println(trial.Title);
				System.out.println(trial.Conditions[0]);
				System.out.println("");
			}
		}
		finally {
			search.close();
		}
	}

	private WebRequests requests;

	private final static Logger log =
		Logger.getLogger(ClinicalTrialsSearch.class.getName());
}
