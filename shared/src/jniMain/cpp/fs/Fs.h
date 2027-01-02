#pragma once

// Virtual file systems addressed by URIs: scheme://[user@]host[:port]/path. Blocking API: every call returns or fails
// within timeout(), files can be cancelled from another thread. Used by GStreamer (GstFs.h), the downloader and JNI.

#include <atomic>
#include <chrono>
#include <cstdint>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace fermata::fs {

// code: POSIX errno: ENOENT, EEXIST, EACCES (authentication or permission), ENOTDIR, EISDIR, ENOTEMPTY, ENOSPC, EXDEV,
// EINVAL (bad URI), ETIMEDOUT, ECANCELED, ECONNREFUSED/EHOSTUNREACH, ENOTSUP, ENOLINK (a symlink that can't be
// followed), EIO otherwise.
struct Error : std::runtime_error {
	int code;

	Error(int code, const std::string &msg) : std::runtime_error(msg), code(code) {}
};

struct Uri {
	std::string scheme; // lower case
	std::string host;		// lower case; IPv6 without brackets
	uint16_t port = 0;	// 0: the scheme default
	std::string path;		// decoded, starts with '/', no trailing '/' except the root "/"

	// Throws Error(EINVAL) if not absolute or malformed. Userinfo is ignored: credentials come from setCredentials.
	static Uri parse(std::string_view s);

	// Path segments are escaped as g_uri_escape_string(segment, G_URI_RESERVED_CHARS_ALLOWED_IN_PATH_ELEMENT, false)
	// does; Kotlin's Vfs.child escapes identically. IPv6 hosts in brackets.
	[[nodiscard]] std::string str() const;

	// scheme://host[:port]: the key of setCredentials.
	[[nodiscard]] std::string server() const;
};

struct Stat {
	bool dir = false;
	uint64_t size = 0;
	int64_t mtime = 0; // ms since the epoch
};

struct Entry {
	std::string name; // decoded
	Stat stat;
};

struct Credentials {
	std::string user; // "DOMAIN\user" for SMB domains
	std::string password;
	std::string key; // private key, PEM text
	std::string passphrase;
};

// Credentials of a server (Uri::server()); nullopt: anonymous/guest. Thread-safe. A change disconnects the idle
// connections of the server (FileSystem::disconnect); open files keep theirs.
void setCredentials(const std::string &server, std::optional<Credentials> creds);

std::optional<Credentials> credentials(const Uri &uri);

// Upper bound of every blocking call, including connecting and authenticating. Default 15 s.
void setTimeout(std::chrono::milliseconds timeout);

std::chrono::milliseconds timeout();

enum class Mode { Read, Write /* create or truncate, readable too */ };

// The credentials a file system accepts: shown by the server dialog.
enum Auth : unsigned { Password = 1, Key = 2 };

// Thread-safe: calls are serialized. cancel() never blocks.
class File {
public:
	virtual ~File() = default;

	// Up to len bytes at pos; 0 at EOF.
	virtual size_t read(uint64_t pos, void *buf, size_t len) = 0;

	// All len bytes at pos; extends the file.
	virtual void write(uint64_t pos, const void *buf, size_t len) = 0;

	virtual uint64_t size() = 0;

	// on: the running call returns or fails with ECANCELED within ~200 ms, later ones fail until cancel(false). For
	// GstBaseSrc unlock/unlock_stop and coroutine cancellation. The file stays usable after cancel(false).
	void cancel(bool on) { cancelled.store(on, std::memory_order_release); }

	[[nodiscard]] bool isCancelled() const { return cancelled.load(std::memory_order_acquire); }

private:
	std::atomic_bool cancelled{false};
};

// Thread-safe.
class FileSystem {
public:
	virtual ~FileSystem() = default;

	[[nodiscard]] virtual std::string_view scheme() const = 0;

	// Auth flags.
	[[nodiscard]] virtual unsigned auth() const = 0;

	virtual std::unique_ptr<File> open(const Uri &uri, Mode mode) = 0;

	// nullopt if missing.
	virtual std::optional<Stat> stat(const Uri &uri) = 0;

	// Without "." and "..". Of a server root (path "/") of a share-based protocol: its shares.
	virtual std::vector<Entry> list(const Uri &uri) = 0;

	// The parent must exist.
	virtual void mkdir(const Uri &uri) = 0;

	// A file or an empty directory.
	virtual void remove(const Uri &uri) = 0;

	// On the same server (and share); replaces an existing file to.
	virtual void rename(const Uri &from, const Uri &to) = 0;

	// Closes the idle pooled connections of the server (Uri::server()).
	virtual void disconnect(std::string_view server) = 0;
};

// Registers fs before init(): tests add their own file systems.
void add(std::unique_ptr<FileSystem> fs);

// Registers the built-in file systems once. Thread-safe, idempotent.
void init();

// All registered file systems, after init().
const std::vector<std::unique_ptr<FileSystem>> &all();

// The file system of the uri's scheme; nullptr if none or not a URI.
FileSystem *find(std::string_view uri);

std::unique_ptr<FileSystem> makeSmb();

} // namespace fermata::fs
