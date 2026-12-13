package smphone.relay;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Everything the relay remembers: who is friends with whom, and messages waiting for someone who is offline. */
final class Store {
	static final int MAX_QUEUED = 200;
	static final int MAX_QUEUED_PHOTOS = 10;

	static final class User {
		String uuid;
		String name;
		Set<String> friends = new LinkedHashSet<>();
		Set<String> requests = new LinkedHashSet<>();
		/** Who this person's phone says they are friends with (see Relay#restore). */
		Set<String> claims = new LinkedHashSet<>();
		List<JsonObject> queue = new ArrayList<>();
		/** This person's friend code, like K7QF-2XMD, worked out from a secret their phone keeps (see Relay#setUpCode). */
		String code;
		/** True when this person only takes friend requests by code, not by username. */
		boolean codeOnly;
		/** Who may send this person photos: "friends" (anyone on their friend list) or "nobody". */
		String photosFrom = "friends";
	}

	/** A group chat. Members can message it, call it, add their own friends and leave. */
	static final class Group {
		String id;
		String name;
		String owner;
		Set<String> members = new LinkedHashSet<>();
		/**
		 * People a member's phone says are in the group, after the relay forgot it (see Relay#restoreGroups). They join
		 * properly once their own phone says so too; until then only their friends' messages reach them.
		 */
		Set<String> pending = new LinkedHashSet<>();
	}

	private static final Gson GSON = new Gson();

	private final Path file;
	private final Map<String, User> users = new LinkedHashMap<>();
	private final Map<String, String> uuidByName = new HashMap<>();
	private final Map<String, String> uuidByCode = new HashMap<>();
	private final Map<String, Group> groups = new LinkedHashMap<>();
	private boolean dirty;

	Store(Path file) {
		this.file = file;
		if (Files.exists(file)) {
			try {
				List<User> saved = GSON.fromJson(Files.readString(file), new TypeToken<List<User>>() {}.getType());
				for (User user : saved) {
					if (user.claims == null) {
						user.claims = new LinkedHashSet<>();
					}

					users.put(user.uuid, user);
					uuidByName.put(key(user.name), user.uuid);
					if (user.code != null) {
						uuidByCode.put(user.code, user.uuid);
					}
				}
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		loadGroups();
	}

	private Path groupsFile() {
		return file.resolveSibling("groups.json");
	}

	private void loadGroups() {
		Path path = groupsFile();
		if (!Files.exists(path)) {
			return;
		}

		try {
			List<Group> saved = GSON.fromJson(Files.readString(path), new TypeToken<List<Group>>() {}.getType());
			for (Group group : saved) {
				if (group.pending == null) {
					group.pending = new LinkedHashSet<>();
				}

				groups.put(group.id, group);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	Group group(String id) {
		return groups.get(id);
	}

	Group newGroup(String id, String name, String owner) {
		Group group = new Group();
		group.id = id;
		group.name = name;
		group.owner = owner;
		groups.put(id, group);
		dirty = true;
		return group;
	}

	void removeGroup(String id) {
		groups.remove(id);
		dirty = true;
	}

	/** The groups someone is properly in. */
	List<Group> groupsOf(String uuid) {
		List<Group> list = new ArrayList<>();
		for (Group group : groups.values()) {
			if (group.members.contains(uuid)) {
				list.add(group);
			}
		}

		return list;
	}

	private static String key(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

	User login(String uuid, String name) {
		User user = users.computeIfAbsent(uuid, u -> new User());
		if (user.name != null) {
			uuidByName.remove(key(user.name), uuid);
		}

		user.uuid = uuid;
		user.name = name;
		uuidByName.put(key(name), uuid);
		dirty = true;
		return user;
	}

	User get(String uuid) {
		return users.get(uuid);
	}

	User byName(String name) {
		String uuid = uuidByName.get(key(name));
		return uuid == null ? null : users.get(uuid);
	}

	User byCode(String code) {
		String uuid = uuidByCode.get(code);
		return uuid == null ? null : users.get(uuid);
	}

	void setCode(User user, String code, boolean codeOnly) {
		if (user.code != null) {
			uuidByCode.remove(user.code, user.uuid);
		}

		user.code = code;
		user.codeOnly = codeOnly;
		uuidByCode.put(code, user.uuid);
		dirty = true;
	}

	boolean enqueue(String uuid, JsonObject message, boolean photo) {
		List<JsonObject> queue = users.get(uuid).queue;
		String id = message.get("id").getAsString();
		if (queue.stream().anyMatch(m -> m.get("id").getAsString().equals(id))) {
			return true; // already waiting: the sender is just trying again
		}

		long photos = queue.stream().filter(m -> !m.get("kind").getAsString().equals("text")).count();
		if (queue.size() >= MAX_QUEUED || photo && photos >= MAX_QUEUED_PHOTOS) {
			return false;
		}

		queue.add(message);
		dirty = true;
		return true;
	}

	void changed() {
		dirty = true;
	}

	void saveIfChanged() throws IOException {
		if (!dirty) {
			return;
		}

		Path parent = file.toAbsolutePath().getParent();
		Files.createDirectories(parent);
		Path temp = parent.resolve(file.getFileName() + ".tmp");
		Files.writeString(temp, GSON.toJson(new ArrayList<>(users.values())));
		Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
		Path groupsTemp = parent.resolve("groups.json.tmp");
		Files.writeString(groupsTemp, GSON.toJson(new ArrayList<>(groups.values())));
		Files.move(groupsTemp, groupsFile(), StandardCopyOption.REPLACE_EXISTING);
		dirty = false;
	}
}
