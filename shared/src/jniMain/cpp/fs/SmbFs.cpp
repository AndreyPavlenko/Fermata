#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <netdb.h>
#include <poll.h>
#endif
#include <algorithm>
#include <cctype>
#include <cerrno>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <thread>
#include <unordered_map>

// The libsmb2 headers depend on the earlier ones.
#include <smb2/smb2.h>

#include <smb2/libsmb2.h>

#include <smb2/libsmb2-raw.h>
#include <smb2/libsmb2-share-enum.h>

#include "Fs.h"

namespace fermata::fs {

namespace {
using Clock = std::chrono::steady_clock;
using Deadline = Clock::time_point;

constexpr size_t IDLE = 4;				// pooled connections per share
constexpr int64_t SLICE_MS = 100; // the cancel latency
constexpr int MAX_LINKS = 16;			// followed per path

Deadline deadline() { return Clock::now() + timeout(); }

// A connection lost to the server or the network: worth one retry on a fresh one.
struct Dropped : Error {
	using Error::Error;
};

[[noreturn]] void fail(int code, const Uri &uri, std::string_view why) {
	throw Error(code, uri.str() + ": " + std::string(why));
}

struct Call {
	bool done = false;
	int status = 0;
	void *data = nullptr;
	std::string link;
};

void onDone(smb2_context *, int status, void *data, void *call) {
	*static_cast<Call *>(call) = {true, status, data, {}};
}

// The link target is freed after the callback.
void onLink(smb2_context *, int status, void *data, void *call) {
	*static_cast<Call *>(call) = {true, status, nullptr, data ? static_cast<const char *>(data) : ""};
}

// The Fs.h code of libsmb2's errno e.
int codeOf(smb2_context *c, int e) {
	switch (uint32_t(smb2_get_nterror(c))) {
	case SMB2_STATUS_LOGON_FAILURE:
		return EACCES; // ECONNREFUSED in libsmb2
	case SMB2_STATUS_FILE_IS_A_DIRECTORY:
		return EISDIR; // EPERM in libsmb2
	case SMB2_STATUS_BAD_NETWORK_NAME:
		return ENOENT; // missing share
	case SMB2_STATUS_STOPPED_ON_SYMLINK:
		return ENOLINK;
	}
	switch (e) {
	case ENOENT:
	case EEXIST:
	case EACCES:
	case ENOTDIR:
	case EISDIR:
	case ENOTEMPTY:
	case ENOSPC:
	case EXDEV:
	case EINVAL:
	case ETIMEDOUT:
	case ECONNREFUSED:
	case EHOSTUNREACH:
	case ENOTSUP:
	case ENOLINK:
		return e;
	case EPERM:
	case EROFS:
	case ETXTBSY:
		return EACCES;
	case ENETUNREACH:
		return EHOSTUNREACH;
	default:
		return EIO;
	}
}

int pollFds(std::vector<pollfd> &fds, int ms) {
#ifdef _WIN32
	return WSAPoll(fds.data(), ULONG(fds.size()), ms);
#else
	int r = poll(fds.data(), fds.size(), ms);
	return r < 0 && errno == EINTR ? 0 : r;
#endif
}

Stat statOf(const smb2_stat_64 &st) {
	// Not smb2_type: it is a link for junctions and directory symlinks.
	return {(st.smb2_attributes & SMB2_FILE_ATTRIBUTE_DIRECTORY) != 0, st.smb2_size,
					int64_t(st.smb2_mtime) * 1000 + int64_t(st.smb2_mtime_nsec / 1000000)};
}

// uri's numeric host and port for libsmb2. getaddrinfo can't be interrupted: it runs in a thread left behind on a
// timeout or cancel.
std::string resolve(const Uri &uri, Deadline dl, const File *f) {
	auto port = uri.port ? ':' + std::to_string(uri.port) : std::string();
	auto join = [&](const std::string &host) {
		return (host.find(':') == std::string::npos ? host : '[' + host + ']') + port;
	};
	in6_addr bin{};
	if (inet_pton(AF_INET, uri.host.c_str(), &bin) == 1 || inet_pton(AF_INET6, uri.host.c_str(), &bin) == 1) {
		return join(uri.host);
	}
	struct State {
		std::mutex mtx;
		std::condition_variable cv;
		bool done = false;
		int rc = 0;
		std::string host;
	};
	auto s = std::make_shared<State>();
	std::thread([s, name = uri.host] {
		addrinfo hints{}, *ai;
		hints.ai_socktype = SOCK_STREAM;
		char host[NI_MAXHOST] = "";
		int rc = getaddrinfo(name.c_str(), nullptr, &hints, &ai);
		if (!rc) {
			rc = getnameinfo(ai->ai_addr, socklen_t(ai->ai_addrlen), host, sizeof(host), nullptr, 0, NI_NUMERICHOST);
			freeaddrinfo(ai);
		}
		std::lock_guard lock(s->mtx);
		s->done = true;
		s->rc = rc;
		s->host = host;
		s->cv.notify_one();
	}).detach();
	std::unique_lock lock(s->mtx);
	while (!s->done) {
		if (f && f->isCancelled()) fail(ECANCELED, uri, "cancelled");
		if (Clock::now() >= dl) fail(ETIMEDOUT, uri, "resolving timed out");
		s->cv.wait_until(lock, std::min(dl, Clock::now() + std::chrono::milliseconds(SLICE_MS)));
	}
	if (s->rc) fail(EHOSTUNREACH, uri, gai_strerror(s->rc));
	return join(s->host);
}

// The share and the path in it of "/share/a/b"; IPC$ for the server root.
std::pair<std::string, const char *> split(const Uri &uri) {
	const char *p = uri.path.c_str() + 1, *slash = std::strchr(p, '/'), *end = slash ? slash : p + std::strlen(p);
	return {*p ? std::string(p, end) : "IPC$", slash ? slash + 1 : end};
}

struct Free {
	void operator()(smb2_context *c) const { smb2_destroy_context(c); }
};

// Used by one thread at a time.
struct Conn {
	std::unique_ptr<smb2_context, Free> ctx;
	std::string id;		 // the credentials it authenticated with
	bool dead = false; // lost after completing its last request
	std::vector<pollfd> fds;

	[[nodiscard]] bool alive() const { return ctx && !dead; }

	// Runs op(ctx, args..., onDone, &call) until dl, or for SLICE_MS more after f's cancel. Throws Error; Dropped if the
	// connection is lost. Destroys ctx when the request is left pending: its state is unknown.
	template <class Op, class... A> Call run(const Uri &uri, Deadline dl, const File *f, Op op, A... args) {
		auto *c = ctx.get();
		smb2_set_error(c, ""); // also clears the previous nterror
		Call call;
		if (int rc = op(c, args..., onDone, &call); rc < 0) fail(rc == -EINVAL ? EINVAL : EIO, uri, smb2_get_error(c));
		auto lose = [&](int code, const std::string &why) {
			ctx.reset(); // completes the pending call
			if (code == EIO) throw Dropped(code, uri.str() + ": " + why);
			fail(code, uri, why);
		};
		// A request usually completes soon: letting it saves a reconnect per GstBaseSrc unlock, i.e. per seek.
		bool cancelled = false;
		while (!call.done) {
			if (!cancelled && f && f->isCancelled()) {
				cancelled = true;
				dl = std::min(dl, Clock::now() + std::chrono::milliseconds(SLICE_MS));
			}
			int64_t left = std::chrono::ceil<std::chrono::milliseconds>(dl - Clock::now()).count();
			if (left <= 0) lose(cancelled ? ECANCELED : ETIMEDOUT, cancelled ? "cancelled" : "timed out");
			size_t n;
			int eyeballs; // >= 0: the delay of connecting to the server's next address
			auto *s = smb2_get_fds(c, &n, &eyeballs);
			if (!n) lose(EIO, "not connected");
			auto ev = short(smb2_which_events(c));
			fds.clear();
			std::for_each(s, s + n, [&](auto fd) { fds.push_back({fd, ev, 0}); });
			int r = pollFds(fds, int(std::min({left, SLICE_MS, eyeballs < 0 ? SLICE_MS : int64_t(eyeballs)})));
			if (r < 0) lose(EIO, "poll failed");
			bool ok = r ? std::all_of(fds.begin(), fds.end(),
																[&](auto &p) { return !p.revents || smb2_service_fd(c, p.fd, p.revents) >= 0; })
									: eyeballs < 0 || smb2_service_fd(c, t_socket(-1), 0) >= 0;
			if (ok) continue;
			if (!call.done) lose(EIO, smb2_get_error(c));
			dead = true;
		}
		if (call.status < 0) {
			int e = -call.status;
			std::string why = *smb2_get_error(c) ? smb2_get_error(c) : std::strerror(e);
			if (e == ENETRESET || e == ECONNRESET || e == EPIPE || e == ENOTCONN) {
				dead = true;
				throw Dropped(EIO, uri.str() + ": " + why);
			}
			fail(codeOf(c, e), uri, why);
		}
		return call;
	}
};

// Replaces the first symlink in path with its target; false if none can be followed: an absolute target is a path on
// the server's disks. So is the one of a junction, but the server follows junctions itself.
bool followLink(Conn &c, const Uri &uri, Deadline dl, const File *f, std::string &path) {
	for (size_t start = 0, end = 0; end != std::string::npos; start = end + 1) {
		end = path.find('/', start);
		std::string link;
		try {
			link = c.run(uri, dl, f, [p = path.substr(0, end)](auto *ctx, auto, void *call) {
								return smb2_readlink_async(ctx, p.c_str(), onLink, call);
							}).link;
		} catch (const Error &e) {
			if (!c.alive()) throw;
			if (e.code != EINVAL) return false;
			continue; // not a link
		}
		std::ranges::replace(link, '\\', '/');
		if (link.empty() || link[0] == '/' || link[1] == ':' || link.starts_with("Volume{")) continue;
		// Servers reject "..".
		std::string target = path.substr(0, start);
		for (size_t b = 0, e; b < link.size(); b = e + 1) {
			e = std::min(link.find('/', b), link.size());
			auto name = std::string_view(link).substr(b, e - b);
			if (name.empty() || name == ".") continue;
			if (name != "..") {
				target.append(name) += '/';
			} else if (target.empty()) {
				return false; // outside the share
			} else {
				target.pop_back();
				target.erase(target.rfind('/') + 1);
			}
		}
		if (end != std::string::npos) {
			target.append(path, end + 1);
		} else if (!target.empty()) {
			target.pop_back();
		}
		path = std::move(target);
		return true;
	}
	return false;
}

// Runs op(path), again for each followed symlink: Windows servers leave them to the client. libsmb2 follows them only
// on open and without resolving "..", which fails with various errors: a file to open, f, is checked on any error.
template <class Op> auto follow(Conn &c, const Uri &uri, Deadline dl, const File *f, std::string path, Op &&op) {
	for (int n = 0;; ++n) {
		try {
			return op(path.c_str());
		} catch (const Error &e) {
			if (!c.alive() || n == MAX_LINKS || (!f && e.code != ENOLINK) || !followLink(c, uri, dl, f, path)) throw;
		}
	}
}

struct Pool {
	std::mutex mtx;
	std::unordered_map<std::string, std::vector<Conn>> idle; // by Uri::server() + '/' + share
};

// A connection to a share: pooled unless fresh, back to the pool unless lost.
struct Lease {
	Pool &pool;
	const std::string key;
	Conn conn;

	Lease(Pool &pool, const Uri &uri, const std::string &share, Deadline dl, const File *f, bool fresh)
			: pool(pool), key(uri.server() + '/' + share) {
		auto creds = credentials(uri);
		auto id = creds ? '+' + creds->user + '\0' + creds->password : std::string();
		if (!fresh) {
			std::lock_guard lock(pool.mtx);
			if (auto it = pool.idle.find(key); it != pool.idle.end()) {
				auto &v = it->second;
				if (auto c = std::find_if(v.rbegin(), v.rend(), [&](auto &x) { return x.id == id; }); c != v.rend()) {
					conn = std::move(*c);
					v.erase(std::next(c).base());
				}
			}
		}
		if (conn.ctx) return;
		conn.ctx.reset(smb2_init_context());
		auto *c = conn.ctx.get();
		if (!c) fail(EIO, uri, "out of memory");
		conn.id = std::move(id);
		smb2_set_authentication(c, SMB2_SEC_NTLMSSP);
		if (creds) {
			auto &user = creds->user;
			auto bs = user.find('\\');
			if (bs != std::string::npos) smb2_set_domain(c, user.substr(0, bs).c_str());
			smb2_set_user(c, user.c_str() + (bs == std::string::npos ? 0 : bs + 1));
			smb2_set_password(c, creds->password.c_str());
		} else {
			smb2_set_password(c, nullptr); // anonymous
		}
		conn.run(uri, dl, f, smb2_connect_share_async, resolve(uri, dl, f).c_str(), share.c_str(), nullptr);
	}

	~Lease() {
		if (!conn.alive()) return;
		std::lock_guard lock(pool.mtx);
		if (auto &v = pool.idle[key]; v.size() < IDLE) v.push_back(std::move(conn));
	}
};

class SmbFile final : public File {
	Pool &pool;
	const Uri uri;
	const std::pair<std::string, const char *> loc; // split(uri)
	int flags;
	std::mutex mtx;
	std::optional<Lease> lease;
	smb2fh *fh = nullptr;

	// Runs f(conn, dl) on the open file: reopens it on a lost connection, retries once on a dropped one.
	template <class F> auto io(F &&f) {
		auto dl = deadline();
		for (bool retry = true;; retry = false) {
			try {
				if (isCancelled()) fail(ECANCELED, uri, "cancelled");
				if (!fh || !lease->conn.alive()) {
					fh = nullptr;
					lease.reset();
					lease.emplace(pool, uri, loc.first, dl, this, !retry);
					auto &c = lease->conn;
					fh = follow(c, uri, dl, this, loc.second, [&](const char *p) {
						return static_cast<smb2fh *>(c.run(uri, dl, this, smb2_open_async, p, flags).data);
					});
					flags &= ~O_TRUNC; // a reopen keeps what was written
				}
				return f(lease->conn, dl);
			} catch (const Dropped &) {
				if (!retry) throw;
			}
		}
	}

public:
	SmbFile(Pool &pool, const Uri &uri, Mode mode)
			: pool(pool), uri(uri), loc(split(this->uri)), flags(mode == Mode::Read ? O_RDONLY : O_RDWR | O_CREAT | O_TRUNC) {
		if (!*loc.second) fail(EINVAL, uri, "not in a share");
		io([](Conn &, Deadline) { return 0; }); // opens
	}

	~SmbFile() override {
		if (!fh || !lease->conn.alive()) return;
		try {
			lease->conn.run(uri, deadline(), nullptr, smb2_close_async, fh);
		} catch (const std::exception &) {}
	}

	size_t read(uint64_t pos, void *buf, size_t len) override {
		std::lock_guard lock(mtx);
		return io([&](Conn &c, Deadline dl) {
			auto n = uint32_t(std::min<uint64_t>(len, smb2_get_max_read_size(c.ctx.get())));
			return size_t(c.run(uri, dl, this, smb2_pread_async, fh, static_cast<uint8_t *>(buf), n, pos).status);
		});
	}

	void write(uint64_t pos, const void *buf, size_t len) override {
		std::lock_guard lock(mtx);
		for (auto *p = static_cast<const uint8_t *>(buf), *end = p + len; p < end;) {
			int n = io([&](Conn &c, Deadline dl) {
				auto n = uint32_t(std::min<size_t>(end - p, smb2_get_max_write_size(c.ctx.get())));
				return c.run(uri, dl, this, smb2_pwrite_async, fh, p, n, pos).status;
			});
			if (n <= 0) fail(EIO, uri, "nothing written");
			p += n;
			pos += uint64_t(n);
		}
	}

	uint64_t size() override {
		std::lock_guard lock(mtx);
		return io([&](Conn &c, Deadline dl) {
			smb2_stat_64 st{};
			c.run(uri, dl, this, smb2_fstat_async, fh, &st);
			return uint64_t(st.smb2_size);
		});
	}
};

class Smb final : public FileSystem {
	Pool pool;

	// Runs f(conn, path in the share, dl) on a pooled connection, retries once on a fresh one if it is dropped. Follows
	// symlinks.
	template <class F> auto with(const Uri &uri, Deadline dl, F &&f) {
		auto [share, path] = split(uri);
		for (bool retry = true;; retry = false) {
			try {
				Lease l(pool, uri, share, dl, nullptr, !retry);
				return follow(l.conn, uri, dl, nullptr, path, [&](const char *p) { return f(l.conn, p, dl); });
			} catch (const Dropped &) {
				if (!retry) throw;
			}
		}
	}

	// Runs op on uri's path in its share.
	template <class Op, class... A> void exec(const Uri &uri, Deadline dl, Op op, A... args) {
		if (!*split(uri).second) fail(EINVAL, uri, "not in a share");
		with(uri, dl, [&](Conn &c, const char *p, Deadline dl) { c.run(uri, dl, nullptr, op, p, args...); });
	}

public:
	[[nodiscard]] std::string_view scheme() const override { return "smb"; }

	[[nodiscard]] unsigned auth() const override { return Password; }

	std::unique_ptr<File> open(const Uri &uri, Mode mode) override { return std::make_unique<SmbFile>(pool, uri, mode); }

	std::optional<Stat> stat(const Uri &uri) override {
		if (uri.path == "/") return Stat{true};
		try {
			return with(uri, deadline(), [&](Conn &c, const char *p, Deadline dl) {
				smb2_stat_64 st{};
				c.run(uri, dl, nullptr, smb2_stat_async, p, &st);
				return statOf(st);
			});
		} catch (const Error &e) {
			if (e.code != ENOENT) throw;
			return std::nullopt;
		}
	}

	std::vector<Entry> list(const Uri &uri) override {
		std::vector<Entry> r;
		with(uri, deadline(), [&](Conn &c, const char *p, Deadline dl) {
			auto *x = c.ctx.get();
			if (uri.path == "/") {
				auto call = c.run(uri, dl, nullptr, smb2_share_enum_async, SMB2_SHARE_INFO_1);
				auto free = [x](smb2_share_enum_reply *d) { smb2_free_data(x, d); };
				std::unique_ptr<smb2_share_enum_reply, decltype(free)> rep(static_cast<smb2_share_enum_reply *>(call.data),
																																	 free);
				if (call.status) fail(call.status == 5 /* WERR_ACCESS_DENIED */ ? EACCES : EIO, uri, "listing shares failed");
				std::for_each_n(rep->share_info.info_1, rep->entries_read, [&](auto &s) {
					if (std::string_view n = s.netname; (s.type & 3) == SMB2_SHARE_TYPE_DISKTREE && !n.ends_with('$')) {
						r.push_back({std::string(n), {true}});
					}
				});
				return;
			}
			auto close = [x](smb2dir *d) { smb2_closedir(x, d); };
			std::unique_ptr<smb2dir, decltype(close)> dir(
					static_cast<smb2dir *>(c.run(uri, dl, nullptr, smb2_opendir_async, p).data), close);
			while (auto *e = smb2_readdir(x, dir.get())) {
				if (std::string_view n = e->name; n != "." && n != "..") r.push_back({std::string(n), statOf(e->st)});
			}
		});
		return r;
	}

	void mkdir(const Uri &uri) override { exec(uri, deadline(), smb2_mkdir_async); }

	void remove(const Uri &uri) override {
		auto dl = deadline();
		try {
			exec(uri, dl, smb2_unlink_async);
		} catch (const Error &e) {
			if (e.code != EISDIR) throw;
			exec(uri, dl, smb2_rmdir_async);
		}
	}

	void rename(const Uri &from, const Uri &to) override {
		auto fs = split(from), ts = split(to);
		auto ieq = [](char a, char b) { return std::tolower((unsigned char)a) == std::tolower((unsigned char)b); };
		if (!*ts.second) fail(EINVAL, to, "not in a share");
		if (from.server() != to.server() || !std::ranges::equal(fs.first, ts.first, ieq)) fail(EXDEV, from, to.str());
		auto dirLen = [](std::string_view p) { return p.rfind('/') + 1; };
		std::string_view fp = fs.second, tp = ts.second;
		bool sameDir = fp.substr(0, dirLen(fp)) == tp.substr(0, dirLen(tp));
		auto dl = deadline();
		auto move = [&] {
			if (!*fs.second) fail(EINVAL, from, "not in a share");
			with(from, dl, [&](Conn &c, const char *p, Deadline dl) {
				// shortcut: symlinks in to's directory are followed only if it is from's, when files are moved between
				// directories
				auto dst = sameDir ? std::string(p, dirLen(p)).append(tp.substr(dirLen(tp))) : std::string(tp);
				c.run(from, dl, nullptr, smb2_rename_async, p, dst.c_str());
			});
		};
		try {
			move();
		} catch (const Error &e) {
			if (e.code != EEXIST) throw;
			exec(to, dl, smb2_unlink_async); // SMB renames replace nothing
			move();
		}
	}

	void disconnect(std::string_view server) override {
		std::lock_guard lock(pool.mtx);
		std::erase_if(pool.idle, [&](auto &kv) { return kv.first.starts_with(server) && kv.first[server.size()] == '/'; });
	}
};
} // namespace

std::unique_ptr<FileSystem> makeSmb() {
#ifdef _WIN32
	static const bool wsa = [] {
		WSADATA d;
		return WSAStartup(MAKEWORD(2, 2), &d) == 0;
	}();
	if (!wsa) throw Error(EIO, "WSAStartup failed");
#endif
	return std::make_unique<Smb>();
}

} // namespace fermata::fs
