/*
** Read about this code at http://shutdownhook.com
** MIT license details at https://github.com/seanno/shutdownhook/blob/main/LICENSE
*/

package com.shutdownhook.backstop;

import java.lang.reflect.Method;
import java.time.Instant;

import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

public class WebResourceTest
{
	private static Method isStaleMethod;

	@BeforeClass
	public static void setup() throws Exception {
		isStaleMethod = WebResource.class.getDeclaredMethod("isStale", Instant.class, int.class);
		isStaleMethod.setAccessible(true);
	}

	private boolean callIsStale(Instant lastModified, int maxAgeHours) throws Exception {
		return (Boolean) isStaleMethod.invoke(null, lastModified, maxAgeHours);
	}

	// --- maxAgeHours disabled (0 or negative) ---

	@Test
	public void testZeroMaxAge() throws Exception {
		Instant ancient = Instant.parse("2000-01-01T00:00:00Z");
		Assert.assertFalse(callIsStale(ancient, 0));
	}

	@Test
	public void testNegativeMaxAge() throws Exception {
		Instant ancient = Instant.parse("2000-01-01T00:00:00Z");
		Assert.assertFalse(callIsStale(ancient, -1));
	}

	// --- null LastModified ---

	@Test
	public void testNullLastModifiedWithMaxAge() throws Exception {
		Assert.assertTrue(callIsStale(null, 24));
	}

	@Test
	public void testNullLastModifiedNoMaxAge() throws Exception {
		Assert.assertFalse(callIsStale(null, 0));
	}

	// --- stale vs fresh ---

	@Test
	public void testStaleResource() throws Exception {
		// 48 hours ago, max age 24 hours => stale
		Instant old = Instant.now().minusSeconds(48 * 60 * 60);
		Assert.assertTrue(callIsStale(old, 24));
	}

	@Test
	public void testFreshResource() throws Exception {
		// 1 hour ago, max age 24 hours => fresh
		Instant recent = Instant.now().minusSeconds(1 * 60 * 60);
		Assert.assertFalse(callIsStale(recent, 24));
	}

	@Test
	public void testJustInsideBoundary() throws Exception {
		// 10 seconds inside the boundary => fresh
		Instant justInside = Instant.now().minusSeconds(24 * 60 * 60 - 10);
		Assert.assertFalse(callIsStale(justInside, 24));
	}

	@Test
	public void testJustPastBoundary() throws Exception {
		// 10 seconds past the boundary => stale
		Instant justPast = Instant.now().minusSeconds(24 * 60 * 60 + 10);
		Assert.assertTrue(callIsStale(justPast, 24));
	}
}
