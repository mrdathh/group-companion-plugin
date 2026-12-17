package com.osrstracker;

import com.osrstracker.model.AccountRef;
import com.osrstracker.model.IngestEvent;
import com.osrstracker.model.SessionData;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.WorldType;
import net.runelite.api.clan.ClanID;
import net.runelite.api.clan.ClanSettings;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Before;
import org.junit.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Session events for realistic game-state sequences: exactly one login per real login, no events on region loads. */
public class SessionTrackerTest
{
	private final Client client = mock(Client.class);
	private final EventSender sender = mock(EventSender.class);
	private final Player player = mock(Player.class);
	private final List<String> events = new ArrayList<>();
	private final AtomicInteger sessionStarts = new AtomicInteger();
	private final AtomicInteger sessionEnds = new AtomicInteger();
	private boolean configured = true;
	/** The account last handed to {@code sender.setOnlineAccount}, and every group name sent with one. */
	private AccountRef online;
	private final List<String> sentGroups = new ArrayList<>();
	private SessionTracker session;

	@Before
	public void setUp()
	{
		when(client.getLocalPlayer()).thenReturn(player);
		when(player.getName()).thenReturn("Tester");
		when(client.getAccountHash()).thenReturn(123456789L);
		when(client.getWorld()).thenReturn(335);
		when(client.getWorldType()).thenReturn(EnumSet.noneOf(WorldType.class));
		when(client.getVarbitValue(anyInt())).thenReturn(0);
		when(sender.isConfigured()).thenAnswer(inv -> configured);
		doAnswer(inv ->
		{
			if (configured)
			{
				IngestEvent e = inv.getArgument(1);
				events.add(e.getType() + "@" + ((SessionData) e.getData()).getWorld());
			}
			return null;
		}).when(sender).enqueue(any(AccountRef.class), any(IngestEvent.class));
		doAnswer(inv ->
		{
			online = inv.getArgument(0);
			if (online != null && online.getGroup() != null)
			{
				sentGroups.add(online.getGroup());
			}
			return null;
		}).when(sender).setOnlineAccount(any());

		session = new SessionTracker(client, sender, new TimeSource());
		session.addListener(new SessionTracker.Listener()
		{
			@Override
			public void onSessionStart()
			{
				sessionStarts.incrementAndGet();
			}

			@Override
			public void onSessionEnd()
			{
				sessionEnds.incrementAndGet();
			}
		});
	}

	/** Game state change followed by a game tick, as the client does. */
	private void state(GameState... states)
	{
		for (GameState s : states)
		{
			session.onGameStateChanged(s);
			if (s == GameState.LOGGED_IN)
			{
				session.onGameTick();
			}
		}
	}

	private void hopTo(int world, WorldType... types)
	{
		when(client.getWorld()).thenReturn(world);
		when(client.getWorldType()).thenReturn(types.length == 0 ? EnumSet.noneOf(WorldType.class) : EnumSet.copyOf(Arrays.asList(types)));
		state(GameState.HOPPING, GameState.LOADING, GameState.LOGGED_IN);
	}

	@Test
	public void fullSessionWithRegionLoadsAndAHop()
	{
		state(GameState.LOGIN_SCREEN, GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals(Collections.singletonList("login@335"), events);

		// Walking across region boundaries: LOADING <-> LOGGED_IN many times.
		for (int i = 0; i < 20; i++)
		{
			state(GameState.LOADING, GameState.LOGGED_IN);
		}
		session.onGameTick();
		assertEquals(Collections.singletonList("login@335"), events);

		hopTo(420);
		assertEquals("a hop between normal worlds sends no session events", Collections.singletonList("login@335"), events);
		assertEquals(1, sessionStarts.get());

		state(GameState.LOGIN_SCREEN);
		assertEquals(Arrays.asList("login@335", "logout@420"), events);
		assertEquals(1, sessionEnds.get());
		assertFalse(session.isActive());
	}

	@Test
	public void secondRealLoginIsAnnouncedAgain()
	{
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		state(GameState.LOGIN_SCREEN);
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals(Arrays.asList("login@335", "logout@335", "login@335"), events);
	}

	@Test
	public void connectionLostAndRecoveredIsTheSameSession()
	{
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		state(GameState.CONNECTION_LOST, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals(Collections.singletonList("login@335"), events);
	}

	@Test
	public void hopToAnExcludedWorldAndBack()
	{
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		hopTo(340, WorldType.SEASONAL);
		assertFalse(session.isActive());
		state(GameState.LOADING, GameState.LOGGED_IN);
		hopTo(301);
		assertTrue(session.isActive());
		assertEquals(Arrays.asList("login@335", "logout@335", "login@301"), events);
	}

	@Test
	public void loginOnAnExcludedWorldSendsNothing()
	{
		when(client.getWorldType()).thenReturn(EnumSet.of(WorldType.DEADMAN));
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN, GameState.LOADING, GameState.LOGGED_IN);
		state(GameState.LOGIN_SCREEN);
		assertTrue(events.isEmpty());
	}

	@Test
	public void pluginStopAndStartMidSessionSendsNoSessionEvents()
	{
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		session.pause();                // plugin disabled
		assertFalse(session.isActive());
		session.requestLoginCheck();    // plugin enabled again while logged in
		session.onGameTick();
		assertTrue(session.isActive());
		assertEquals(Collections.singletonList("login@335"), events);
		assertEquals("snapshots are captured again on resume", 2, sessionStarts.get());

		state(GameState.LOGIN_SCREEN);
		assertEquals(Arrays.asList("login@335", "logout@335"), events);
	}

	@Test
	public void pluginStartedMidSessionAnnouncesTheLoginOnce()
	{
		session.requestLoginCheck();
		session.onGameTick();
		session.onGameTick();
		assertEquals(Collections.singletonList("login@335"), events);
	}

	@Test
	public void clientShutdownSendsLogout()
	{
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		session.shutdown();
		assertEquals(Arrays.asList("login@335", "logout@335"), events);
	}

	@Test
	public void configuredMidSessionSendsLoginButNeverLogout()
	{
		configured = false;
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertTrue(events.isEmpty());

		configured = true;
		session.onServerConfigChanged();   // URL/token/consent became valid
		assertEquals(Collections.singletonList("login@335"), events);
		assertEquals(2, sessionStarts.get());

		session.onServerConfigChanged();   // e.g. a new token for another server user
		assertEquals("a new destination gets a login, the old one no logout",
			Arrays.asList("login@335", "login@335"), events);
		assertEquals(0, sessionEnds.get());

		state(GameState.LOGIN_SCREEN);
		assertEquals(Arrays.asList("login@335", "login@335", "logout@335"), events);
	}

	@Test
	public void noLogoutWhenTheLoginWasNeverSent()
	{
		configured = false;
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		configured = true;
		state(GameState.LOGIN_SCREEN);
		assertTrue(events.isEmpty());
	}

	@Test
	public void groupNameIsAddedWhenKnownWithoutASecondLogin()
	{
		when(client.getVarbitValue(anyInt())).thenReturn(4); // GROUP_IRONMAN
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		org.mockito.Mockito.verify(sender).setOnlineAccount(new AccountRef("123456789", "Tester", "GROUP_IRONMAN", 335));

		groupClan("The Irons");
		session.onGameTick();
		org.mockito.Mockito.verify(sender).setOnlineAccount(new AccountRef("123456789", "Tester", "GROUP_IRONMAN", 335, "The Irons"));

		// Briefly absent clan data (loading, hop) keeps the name.
		groupClan(null);
		hopTo(420);
		session.onGameTick();
		org.mockito.Mockito.verify(sender).setOnlineAccount(new AccountRef("123456789", "Tester", "GROUP_IRONMAN", 420, "The Irons"));
		assertEquals(Collections.singletonList("login@335"), events);
	}

	@Test
	public void groupNameOnlyForGroupIronmanTypes()
	{
		assertEquals("The Irons", SessionTracker.groupFor("GROUP_IRONMAN", "The Irons"));
		assertEquals("The Irons", SessionTracker.groupFor("HARDCORE_GROUP_IRONMAN", "The Irons"));
		assertEquals("The Irons", SessionTracker.groupFor("UNRANKED_GROUP_IRONMAN", "The Irons"));
		assertNull(SessionTracker.groupFor("GROUP_IRONMAN", null));
		for (String type : new String[]{"NORMAL", "IRONMAN", "ULTIMATE_IRONMAN", "HARDCORE_IRONMAN", null})
		{
			assertNull(type, SessionTracker.groupFor(type, "The Irons"));
		}
		// The varbit values the game uses map onto the group types.
		assertEquals("The Irons", SessionTracker.groupFor(SessionTracker.accountType(4), "The Irons"));
		assertEquals("The Irons", SessionTracker.groupFor(SessionTracker.accountType(5), "The Irons"));
		assertEquals("The Irons", SessionTracker.groupFor(SessionTracker.accountType(6), "The Irons"));
		assertNull(SessionTracker.groupFor(SessionTracker.accountType(0), "The Irons"));
	}

	@Test
	public void nonGroupAccountNeverSendsTheClanName()
	{
		// The client still holds group ironman clan data, e.g. from a group ironman logged in before on this client.
		groupClan("The Irons");
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		for (int i = 0; i < 5; i++)
		{
			session.onGameTick();
		}
		hopTo(420);
		assertNull(online.getGroup());
		assertFalse(sentGroups.contains("The Irons"));
	}

	@Test
	public void leavingTheGroupDropsTheNameAndRejoiningAddsIt()
	{
		when(client.getVarbitValue(anyInt())).thenReturn(4); // GROUP_IRONMAN
		groupClan("The Irons");
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals("The Irons", online.getGroup());

		// Left the group: the type becomes a regular account while the clan data may still be there.
		when(client.getVarbitValue(anyInt())).thenReturn(0);
		session.refreshAccountType();
		assertEquals("NORMAL", online.getType());
		assertNull(online.getGroup());
		session.onGameTick();
		hopTo(420);
		assertNull(online.getGroup());

		// A group type again: the name comes back on the next tick.
		when(client.getVarbitValue(anyInt())).thenReturn(6); // UNRANKED_GROUP_IRONMAN
		session.refreshAccountType();
		session.onGameTick();
		assertEquals("UNRANKED_GROUP_IRONMAN", online.getType());
		assertEquals("The Irons", online.getGroup());

		// Within the group types the name stays, also while the clan data is briefly absent.
		when(client.getVarbitValue(anyInt())).thenReturn(4);
		groupClan(null);
		session.refreshAccountType();
		session.onGameTick();
		assertEquals("GROUP_IRONMAN", online.getType());
		assertEquals("The Irons", online.getGroup());
		assertEquals(Collections.singletonList("login@335"), events);
	}

	@Test
	public void nextCharacterOnTheSameClientStartsWithoutTheGroup()
	{
		when(client.getVarbitValue(anyInt())).thenReturn(4);
		groupClan("The Irons");
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals("The Irons", online.getGroup());

		// Log out, then log in on an alt that is not a group ironman; the clan data is stale but still held.
		state(GameState.LOGIN_SCREEN);
		when(client.getAccountHash()).thenReturn(987654321L);
		when(player.getName()).thenReturn("Alt");
		when(client.getVarbitValue(anyInt())).thenReturn(0);
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		session.onGameTick();
		assertEquals("987654321", online.getHash());
		assertNull(online.getGroup());

		// Another group ironman without its clan data yet: nothing carried over from the first character.
		state(GameState.LOGIN_SCREEN);
		groupClan(null);
		when(client.getAccountHash()).thenReturn(555L);
		when(client.getVarbitValue(anyInt())).thenReturn(4);
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		assertEquals("555", online.getHash());
		assertNull(online.getGroup());
	}

	@Test
	public void accountSwitchWithoutTheLoginScreenStartsFresh()
	{
		when(client.getVarbitValue(anyInt())).thenReturn(4);
		groupClan("The Irons");
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);

		groupClan(null);
		when(client.getAccountHash()).thenReturn(987654321L);
		state(GameState.LOADING, GameState.LOGGED_IN);
		assertEquals("987654321", online.getHash());
		assertNull("a different hash does not inherit the previous group", online.getGroup());
	}

	private void groupClan(String name)
	{
		if (name == null)
		{
			when(client.getClanSettings(ClanID.GROUP_IRONMAN)).thenReturn(null);
			return;
		}
		ClanSettings settings = mock(ClanSettings.class);
		when(settings.getName()).thenReturn(name);
		when(client.getClanSettings(ClanID.GROUP_IRONMAN)).thenReturn(settings);
	}

	@Test
	public void resnapshotOnlyTouchesOneCollector()
	{
		AtomicInteger one = new AtomicInteger();
		SessionTracker.Listener single = new SessionTracker.Listener()
		{
			@Override
			public void onSessionStart()
			{
				one.incrementAndGet();
			}

			@Override
			public void onSessionEnd()
			{
			}
		};
		session.resnapshot(single);
		assertEquals("nothing while logged out", 0, one.get());
		state(GameState.LOGGING_IN, GameState.LOADING, GameState.LOGGED_IN);
		int before = sessionStarts.get();
		session.resnapshot(single);
		assertEquals(1, one.get());
		assertEquals(before, sessionStarts.get());
		assertEquals(Collections.singletonList("login@335"), events);
	}
}
