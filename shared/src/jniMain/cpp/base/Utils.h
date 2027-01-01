#pragma once

#include <algorithm>
#include <cassert>
#include <cctype>
#include <condition_variable>
#include <cstddef>
#include <iterator>
#include <mutex>
#include <string_view>
#include <utility>
#include <vector>

// hlsdemux2 appends marker ("/audio-") + NAME to the upstream stream ID: NAME, empty if it only repeats lang.
inline std::string_view hlsRenditionName(std::string_view sid, std::string_view marker, std::string_view lang) {
	const size_t i = sid.find(marker);
	if (i == std::string_view::npos) return {};
	const std::string_view name = sid.substr(i + marker.size());
	return std::equal(name.begin(), name.end(), lang.begin(), lang.end(),
										[](unsigned char a, unsigned char b) { return std::tolower(a) == std::tolower(b); })
						 ? std::string_view{}
						 : name;
}

template <typename T> struct RingBuffer {
	explicit RingBuffer(size_t maxSize) : maxSize(maxSize) { assert(maxSize > 0); }

	// Reader iterator. The iterator increments readerPos, after that writer can
	// overwrite them. Thus, the elements could be read only once.
	// Must only be used as:
	//    for (auto &x : ring) { ... }
	struct SinglePassIterator {

	public:
		explicit SinglePassIterator(RingBuffer<T> &buffer) : buffer(buffer) {}
		const T &operator*() const {
			assert(buffer.readerPos <= buffer.writerPos);
			return buffer.buffer.begin()[buffer.readerPos % buffer.maxSize];
		}

		SinglePassIterator &operator++() {
			assert(buffer.readerPos < buffer.writerPos);
			++buffer.readerPos;
			return *this;
		}

		bool operator!=(const SinglePassIterator &o) const {
			assert(&buffer == &o.buffer);
			return buffer.readerPos < buffer.writerPos;
		}

	private:
		RingBuffer<T> &buffer;
	};

	[[nodiscard]] size_t getMaxSize() const { return maxSize; }
	[[nodiscard]] size_t getReaderPos() const { return readerPos; }
	[[nodiscard]] size_t getWriterPos() const { return writerPos; }
	[[nodiscard]] size_t size() const { return writerPos - readerPos; }

	[[nodiscard]]
	SinglePassIterator begin() {
		return SinglePassIterator(*this);
	}
	[[nodiscard]]
	SinglePassIterator end() {
		return SinglePassIterator(*this);
	}

	[[nodiscard]] const T &last() const {
		assert(size() > 0);
		return buffer[(writerPos - 1) % maxSize];
	}

	// Read by absolute position without consuming, for readers that may look at
	// the same element more than once.
	[[nodiscard]] const T &at(size_t pos) const {
		assert(pos >= readerPos && pos < writerPos);
		return buffer[pos % maxSize];
	}

	void advance(size_t count) {
		assert(count <= size());
		readerPos += count;
	}

	size_t write(const T *begin, size_t count = 1) { return count == 0 ? 0 : write(begin, begin + count); }

	// Write as many as possible without overwriting readerPos. The buffer
	// capacity is limited by maxSize.
	size_t write(const T *begin, const T *end) {
		if (begin == end) return 0;
		assert(begin < end);
		size_t written = 0;
		auto count = static_cast<size_t>(end - begin);
		if (buffer.size() < maxSize) {
			written = std::min(count, maxSize - buffer.size());
			buffer.insert(buffer.end(), begin, begin + written);
			begin += written;
			writerPos += written;
		}

		count = std::min<size_t>(count - written, maxSize - writerPos + readerPos);
		if (count == 0) return written;

		auto buf = buffer.begin();
		auto rp = readerPos % maxSize;
		auto wp = writerPos % maxSize;
		size_t n = std::min(count, (rp > wp ? rp : maxSize) - wp);
		end = begin + n;
		std::copy(begin, end, buf + wp);
		if (count > n) std::copy(end, end + (count - n), buf);
		writerPos += count;
		return written + count;
	}

	// Transfer as many elements as possible to dst.
	size_t transfer(RingBuffer<T> &dst) {
		assert(this != &dst);
		size_t transferred = 0;
		size_t count = std::min(size(), dst.maxSize - dst.size());
		while (count > 0) {
			auto rp = readerPos % maxSize;
			size_t n = std::min(count, maxSize - rp);
			n = dst.write(&buffer[rp], &buffer[rp] + n);
			readerPos += n;
			transferred += n;
			count -= n;
			if (n == 0) break;
		}
		return transferred;
	}

	void compact() {
		if (buffer.size() >= maxSize) return;
		auto rp = readerPos % maxSize;
		if (rp == 0) return;
		buffer.erase(buffer.begin(), buffer.begin() + rp);
		auto shift = maxSize - rp;
		readerPos += shift;
		writerPos += shift;
	}

	std::pair<T *, T *> flatten(bool consume = false) {
		auto s = size();
		if (s == 0) return std::make_pair(nullptr, nullptr);

		if (buffer.size() < maxSize) {
			compact();
			if (consume) readerPos += s;
			return std::make_pair(&buffer[0], &buffer[0] + s);
		}

		auto rp = readerPos % maxSize;
		auto wp = writerPos % maxSize;
		if (rp > wp || (rp == wp && writerPos != readerPos)) {
			auto buf = buffer.begin();
			auto shift = maxSize - rp;
			std::rotate(buf, buf + rp, buf + maxSize);
			readerPos += shift;
			writerPos += shift;
			if (consume) readerPos += s;
			return std::make_pair(&buffer[0], &buffer[0] + s);
		}

		if (consume) readerPos += s;
		return std::make_pair(&buffer[rp], &buffer[wp]);
	}

	// Seek reader position to pos.
	void seek(size_t pos) {
		assert(pos >= readerPos);
		assert(pos <= writerPos);
		readerPos = pos;
	}

	// Rewind reader
	void rewind(size_t count) {
		count = std::min(count, readerPos - (writerPos - buffer.size()));
		assert(readerPos >= count);
		assert(readerPos - count >= writerPos - buffer.size());
		readerPos -= count;
	}

	// Drop written
	void drop(size_t count) {
		assert(count <= size());
		writerPos -= count;
	}

	void clear() {
		buffer.clear();
		readerPos = writerPos = 0;
	}

private:
	friend struct SinglePassIterator;
	size_t maxSize;
	std::vector<T> buffer{};
	size_t readerPos{0};
	size_t writerPos{0};
};
