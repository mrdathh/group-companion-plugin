package com.osrstracker;

import com.osrstracker.model.AccountRef;
import com.osrstracker.model.EventType;
import com.osrstracker.model.IngestEvent;
import com.osrstracker.model.SessionData;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.WorldType;
import net.runelite.api.clan.ClanChannel;
import net.runelite.api.clan.ClanID;
import net.runelite.api.clan.ClanSettings;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.util.Text;

/**
 * Tracks the logged-in account and gates everything that is sent: an event is only emitted while a
 * session is active (logged in, name and account hash known, world not excluded).
 */
@Slf4j
@Singleton
public class SessionTracker
{
	/** Worlds on which nothing is sent (docs/PROTOCOL.md, "When things are sent"). */
	static final Set<WorldType> EXCLUDED_WORLDS = EnumSet.of(
		WorldType.SEASONAL,
		WorldType.DEADMAN,
		WorldType.FRESH_START_WORLD,
		WorldType.TOURNAMENT_WORLD,
		WorldType.BETA_WORLD,
		WorldType.NOSAVE_MODE,
		WorldType.QUEST_SPEEDRUNNING,
		WorldType.PVP_ARENA);

	private static final String[] ACCOUNT_TYPES = {
		"NORMAL", "IRONMAN", "ULTIMATE_IRONMAN", "HARDCORE_IRONMAN",
		"GROUP_IRONMAN", "HARDCORE_GROUP_IRONMAN", "UNRANKED_GROUP_IRONMAN",
	};

	/** Notified on the client thread (or the shutdown thread for the final end). */
	public interface Listener
	{
		/** A session started, or the server config changed during one: capture and emit every snapshot. */
		void onSessionStart();

		/**
		 * The session is ending (it is still active during this call, so already-captured data may be emitted).
		 * May run off the client thread (plugin stop, client shutdown): must not read game state.
		 */
		void onSessionEnd();
	}

	private final Client client;
	private final EventSender sender;
	private final TimeSource time;
	private final List<Listener> listeners = new CopyOnWriteArrayList<>();

	private volatile AccountRef account;
	/**
	 * Hash of the account whose {@code login} was delivered to the queue for the current game login, with no
	 * {@code logout} since. Survives a plugin stop/start (the instance is kept), so re-enabling the plugin does
	 * not announce a second login. Cleared on the login screen and whenever a logout is sent.
	 */
	private volatile String announcedHash;
	private boolean awaitingLogin;

	@Inject
	SessionTracker(Client client, EventSender sender, TimeSource time)
	{
		this.client = client;
		this.sender = sender;
		this.time = time;
	}

	public void addListener(Listener listener)
	{
		listeners.add(listener);
	}

	public void clearListeners()
	{
		listeners.clear();
	}

	public boolean isActive()
	{
		return account != null;
	}

	/** Account type of the running session (protocol AccountType name), or null when none. */
	public String accountType()
	{
		AccountRef a = account;
		return a == null ? null : a.getType();
	}

	/** Emit an event for the current session, stamped now. Ignored when no session is active. */
	public void emit(EventType type, Object data)
	{
		emit(type, data, time.now());
	}

	public void emit(EventType type, Object data, Instant at)
	{
		AccountRef a = account;
		if (a != null)
		{
			sender.enqueue(a, IngestEvent.create(type, data, at));
		}
	}

	/** Emit a snapshot now even if it is unchanged since the last accepted send (live-status refresh). */
	public void emitRefresh(EventType type, Object data)
	{
		AccountRef a = account;
		if (a != null)
		{
			sender.enqueue(a, IngestEvent.create(type, data, time.now()), true);
		}
	}

	// ------------------------------------------------------------------ driven by the plugin (client thread)

	public void onGameStateChanged(GameState state)
	{
		switch (state)
		{
			case LOGGED_IN:
				// Also after every region load (LOADING -> LOGGED_IN) and hop: resolving is idempotent and
				// only starts a session when none is running.
				awaitingLogin = true;
				break;
			case LOGIN_SCREEN:
				awaitingLogin = false;
				endSession(true);
				announcedHash = null;
				break;
			default:
				break;
		}
	}

	/** Called every game tick: completes a pending login once the name and account hash are known. */
	public void onGameTick()
	{
		if (!awaitingLogin)
		{
			refreshGroup();
			return;
		}
		Player local = client.getLocalPlayer();
		long hash = client.getAccountHash();
		if (local == null || local.getName() == null || hash == -1)
		{
			return;
		}
		awaitingLogin = false;

		boolean allowed = isAllowedWorld(client.getWorldType());
		String type = readAccountType();
		AccountRef next = new AccountRef(Long.toString(hash), local.getName(), type, client.getWorld(), groupFor(type, readGroup()));
		AccountRef current = account;
		if (current != null && (!allowed || !current.getHash().equals(next.getHash())))
		{
			endSession(true); // hop to an excluded world, or a different account
			current = null;
		}
		if (!allowed)
		{
			log.debug("Group Companion: world {} is excluded, not sending", client.getWorld());
			return;
		}
		if (current == null)
		{
			startSession(next);
		}
		else
		{
			// Same account (hash) as the running session, e.g. a hop: keep a known group name while the clan data
			// is briefly absent, but only while the account is still a group ironman.
			if (next.getGroup() == null && current.getGroup() != null)
			{
				next = next.withGroup(groupFor(next.getType(), current.getGroup()));
			}
		}
		if (current != null && !current.equals(next))
		{
			// World hop (or name/type change) within the same session: later requests carry the new values.
			account = next;
			sender.setOnlineAccount(next);
		}
	}

	/**
	 * The group ironman group's name: {@code client.getClanSettings(ClanID.GROUP_IRONMAN)}, or the group's clan
	 * channel when the settings are not there yet. The game sends these a few ticks after login, so the name may be
	 * unknown at the first request; it is added as soon as it is known (no second login). Only the group's name
	 * is used, nothing about its members.
	 */
	String readGroup()
	{
		ClanSettings settings = client.getClanSettings(ClanID.GROUP_IRONMAN);
		String name = settings == null ? null : settings.getName();
		if (name == null || name.isEmpty())
		{
			ClanChannel channel = client.getClanChannel(ClanID.GROUP_IRONMAN);
			name = channel == null ? null : channel.getName();
		}
		return name == null || name.trim().isEmpty() ? null : Text.removeTags(name).trim();
	}

	/** Whether the protocol account type is one of the group ironman types. */
	static boolean isGroupType(String accountType)
	{
		return "GROUP_IRONMAN".equals(accountType)
			|| "HARDCORE_GROUP_IRONMAN".equals(accountType)
			|| "UNRANKED_GROUP_IRONMAN".equals(accountType);
	}

	/**
	 * The {@code account.group} to send: the clan's group name only while the account type is a group ironman
	 * type, else null. The client can still hold group ironman clan data from a previous character logged in on
	 * the same client, so the clan name alone never decides it.
	 */
	static String groupFor(String accountType, String clanName)
	{
		return isGroupType(accountType) ? clanName : null;
	}

	/** Add or change the group name of the running session when the game's value differs (client thread). */
	public void refreshGroup()
	{
		AccountRef a = account;
		if (a == null)
		{
			return;
		}
		String group = groupFor(a.getType(), readGroup());
		// Only add or change: the clan data can be briefly absent (e.g. while loading), which must not drop it.
		// Dropping happens when the account type stops being a group type (refreshAccountType).
		if (group != null && !group.equals(a.getGroup()))
		{
			account = a.withGroup(group);
			sender.setOnlineAccount(account);
		}
	}

	/**
	 * The account type varbit changed (e.g. a hardcore ironman died, or the player left the group). A change to a
	 * type that is not a group type drops the group name; a change to a group type gets it from
	 * {@link #refreshGroup()} on the next tick.
	 */
	public void refreshAccountType()
	{
		AccountRef a = account;
		if (a != null)
		{
			String type = readAccountType();
			if (!type.equals(a.getType()))
			{
				account = new AccountRef(a.getHash(), a.getRsn(), type, a.getWorld(), groupFor(type, a.getGroup()));
				sender.setOnlineAccount(account);
			}
		}
	}

	/**
	 * The destination (URL, token or consent) really changed (client thread). If a session is running, the
	 * newly configured server is told about it: a {@code login} and every snapshot. Never a {@code logout}:
	 * the old destination is simply no longer used.
	 */
	public void onServerConfigChanged()
	{
		AccountRef a = account;
		if (a != null && sender.isConfigured())
		{
			announcedHash = null;
			sendLogin(a);
			listeners.forEach(Listener::onSessionStart);
		}
	}

	/** Capture and emit one collector's snapshots again, e.g. after its data group was switched on (client thread). */
	public void resnapshot(Listener listener)
	{
		if (account != null && listener != null)
		{
			listener.onSessionStart();
		}
	}

	/**
	 * The plugin is being stopped while the game may still be running: flush what collectors hold, stop the
	 * session, but send no {@code logout} (the player did not log out; the server marks the account offline
	 * on its own after its timeout, and the next start resumes without a second {@code login}).
	 */
	public void pause()
	{
		awaitingLogin = false;
		endSession(false);
	}

	/** The client is shutting down: a real end of the session, with {@code logout}. */
	public void shutdown()
	{
		awaitingLogin = false;
		endSession(true);
		announcedHash = null;
	}

	/** Re-check the login state, e.g. when the plugin starts while already logged in. */
	public void requestLoginCheck()
	{
		awaitingLogin = true;
	}

	// ------------------------------------------------------------------ internals

	static boolean isAllowedWorld(Set<WorldType> worldTypes)
	{
		for (WorldType t : worldTypes)
		{
			if (EXCLUDED_WORLDS.contains(t))
			{
				return false;
			}
		}
		return true;
	}

	static String accountType(int varbitValue)
	{
		return varbitValue >= 0 && varbitValue < ACCOUNT_TYPES.length ? ACCOUNT_TYPES[varbitValue] : "NORMAL";
	}

	private String readAccountType()
	{
		return accountType(client.getVarbitValue(VarbitID.IRONMAN));
	}

	private void startSession(AccountRef next)
	{
		account = next;
		sender.setOnlineAccount(next);
		if (!next.getHash().equals(announcedHash))
		{
			sendLogin(next);
		}
		listeners.forEach(Listener::onSessionStart);
	}

	/** Queue a login for the configured server; remembered only if it can actually be sent. */
	private void sendLogin(AccountRef a)
	{
		if (sender.isConfigured())
		{
			sender.enqueue(a, IngestEvent.create(EventType.LOGIN, new SessionData(a.getWorld()), time.now()));
			announcedHash = a.getHash();
		}
	}

	private void endSession(boolean logout)
	{
		AccountRef a = account;
		if (a == null)
		{
			return;
		}
		// Collectors first, so loot or containers still waiting for their timer go out before the logout.
		listeners.forEach(Listener::onSessionEnd);
		if (logout && a.getHash().equals(announcedHash))
		{
			sender.enqueue(a, IngestEvent.create(EventType.LOGOUT, new SessionData(a.getWorld()), time.now()));
			announcedHash = null;
		}
		account = null;
		sender.setOnlineAccount(null);
	}
}
