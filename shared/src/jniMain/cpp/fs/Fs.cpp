#include <algorithm>
#include <cerrno>
#include <map>
#include <mutex>
#include <tuple>

#include "Fs.h"

namespace fermata::fs {

namespace {
std::mutex credsMtx;
std::map<std::string, Credentials, std::less<>> creds;
std::atomic<std::chrono::milliseconds> tmo{std::chrono::seconds(15)};
std::vector<std::unique_ptr<FileSystem>> fss;
std::once_flag once;

char lower(char c) { return c >= 'A' && c <= 'Z' ? char(c - 'A' + 'a') : c; }

int hex(char c) {
	if (c >= '0' && c <= '9') return c - '0';
	c = lower(c);
	return c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
}

[[noreturn]] void bad(std::string_view uri) { throw Error(EINVAL, "Invalid URI: " + std::string(uri)); }
} // namespace

Uri Uri::parse(std::string_view s) {
	Uri u;
	auto sep = s.find("://");
	if (sep == 0 || sep == std::string_view::npos || s.find_first_of("?#") != std::string_view::npos) bad(s);
	for (size_t i = 0; i < sep; i++) {
		char c = lower(s[i]);
		if (!(c >= 'a' && c <= 'z') && (i == 0 || !((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.'))) bad(s);
		u.scheme += c;
	}
	auto rest = s.substr(sep + 3);
	auto auth = rest.substr(0, rest.find('/'));
	auto path = rest.substr(auth.size());
	if (auto at = auth.rfind('@'); at != std::string_view::npos) auth.remove_prefix(at + 1);
	std::string_view port;
	if (auth.starts_with('[')) {
		auto end = auth.find(']');
		if (end == std::string_view::npos || (end + 1 < auth.size() && auth[end + 1] != ':')) bad(s);
		u.host = auth.substr(1, end - 1);
		port = auth.substr(std::min(end + 2, auth.size()));
	} else {
		auto colon = auth.find(':');
		u.host = auth.substr(0, colon);
		if (colon != std::string_view::npos) port = auth.substr(colon + 1);
	}
	std::transform(u.host.begin(), u.host.end(), u.host.begin(), lower);
	unsigned p = 0;
	for (char c : port) {
		if (c < '0' || c > '9' || (p = p * 10 + unsigned(c - '0')) > 65535) bad(s);
	}
	u.port = uint16_t(p);
	u.path.reserve(path.size() + 1);
	for (size_t i = 0; i < path.size(); i++) {
		if (path[i] != '%') {
			u.path += path[i];
			continue;
		}
		int h = i + 2 < path.size() ? hex(path[i + 1]) : -1, l = h < 0 ? -1 : hex(path[i + 2]);
		if (l < 0 || (h | l) == 0) bad(s); // %00 would cut C strings
		u.path += char(h << 4 | l);
		i += 2;
	}
	if (u.path.empty()) u.path = "/";
	else if (u.path.size() > 1 && u.path.back() == '/') u.path.pop_back();
	return u;
}

std::string Uri::server() const {
	auto r = scheme + "://";
	r += host.find(':') == std::string::npos ? host : '[' + host + ']';
	if (port) r += ':' + std::to_string(port);
	return r;
}

std::string Uri::str() const {
	static constexpr char digits[] = "0123456789ABCDEF";
	// Unreserved and G_URI_RESERVED_CHARS_ALLOWED_IN_PATH_ELEMENT, '/' separates the segments.
	static constexpr std::string_view safe = "/-._~!$&'()*+,;=:@";
	auto r = server();
	for (unsigned char c : path) {
		if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
				safe.find(char(c)) != std::string_view::npos) {
			r += char(c);
		} else {
			r += '%';
			r += digits[c >> 4];
			r += digits[c & 15];
		}
	}
	return r;
}

void setCredentials(const std::string &server, std::optional<Credentials> c) {
	{
		std::lock_guard lock(credsMtx);
		auto it = creds.find(server);
		auto tie = [](const Credentials &x) { return std::tie(x.user, x.password, x.key, x.passphrase); };
		if (it == creds.end() ? !c : c && tie(it->second) == tie(*c)) return;
		if (c) creds.insert_or_assign(server, std::move(*c));
		else creds.erase(it);
	}
	if (auto fs = find(server)) fs->disconnect(server);
}

std::optional<Credentials> credentials(const Uri &uri) {
	std::lock_guard lock(credsMtx);
	auto it = creds.find(uri.server());
	return it == creds.end() ? std::nullopt : std::optional(it->second);
}

void setTimeout(std::chrono::milliseconds t) { tmo.store(t, std::memory_order_relaxed); }

std::chrono::milliseconds timeout() { return tmo.load(std::memory_order_relaxed); }

void add(std::unique_ptr<FileSystem> fs) { fss.push_back(std::move(fs)); }

void init() {
#ifdef FERMATA_SMB
	std::call_once(once, [] { fss.push_back(makeSmb()); });
#endif
}

const std::vector<std::unique_ptr<FileSystem>> &all() { return fss; }

FileSystem *find(std::string_view uri) {
	auto scheme = uri.substr(0, uri.find("://"));
	if (scheme.size() == uri.size()) return nullptr;
	auto it = std::find_if(fss.begin(), fss.end(), [&](auto &fs) {
		return std::ranges::equal(fs->scheme(), scheme, [](char a, char b) { return a == lower(b); });
	});
	return it == fss.end() ? nullptr : it->get();
}

} // namespace fermata::fs
