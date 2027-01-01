#include "TestHarness.h"
#include "ai/stt/parakeet/EuroLangId.h"

TEST(euroLanguageAccuracy) {
	struct Sample {
		std::string_view lang, text;
	};
	static constexpr Sample samples[] = {
#include "EuroLangIdSamples.inc"
	};
	int correct = 0, major = 0, majors = 0, pair = 0, pairs = 0;
	for (auto [lang, text] : samples) {
		auto result = EuroLangId::detect(text);
		CHECK(result.characters >= 40);
		const bool match = result.lang == lang;
		correct += match;
		if (std::string_view("de en fr es it pt").find(lang) != std::string_view::npos) {
			++majors;
			major += match;
		}
		if (std::string_view("cs sk hr sl bg ru uk da sv es pt de nl").find(lang) != std::string_view::npos) {
			++pairs;
			pair += match;
		}
	}
	static_assert(std::size(samples) >= 500);
	CHECK(correct * 100 >= 96 * static_cast<int>(std::size(samples)));
	CHECK(major * 100 >= 98 * majors);
	CHECK(pair * 100 >= 92 * pairs);
}

TEST(euroLanguageSwitch) {
	EuroLangId opening;
	CHECK(opening.resolve("20:00", "auto").empty());
	CHECK(opening.resolve("100%", "de") == "de");
	for (auto lang : {"de", "auto"}) {
		EuroLangId id;
		CHECK(id.resolve("This is a very special offer for you and your family today.", lang) == "en");
		CHECK(id.resolve("Wir berichten heute über die Nachrichten aus Deutschland.", lang) == "de");
		CHECK(id.resolve("Die nächste Sendung beginnt in wenigen Minuten.", lang) == "de");
		CHECK(id.resolve("Jetzt.", lang) == "de");
	}
	CHECK(EuroLangId::detect("der×die÷das").margin == EuroLangId::detect("der die das").margin);
	for (auto shortText : {"No", "Hallo", "tak", "Добрий день", "da", "Si"})
		CHECK(!EuroLangId::detect(shortText).confident());
}
