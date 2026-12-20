//! Язык интерфейса (3 декабря 2026; первый — русский, по просьбе читателя
//! поставить Brevier бабушке).
//!
//! Ключ перевода — сам английский текст, как в gettext: код читается как
//! раньше, а непереведённое честно остаётся английским, а не пустым местом
//! или именем ключа. Каталоги — `po/<язык>.po` в формате gettext: его знают
//! Poedit, Weblate и любой переводчик; в бинарник они вшиты, файлов рядом
//! с программой не ищем. Перечень строк из кода и сверка каталогов —
//! `po/update.py`.
//!
//! Язык ставит интерфейс один раз при запуске — выбранный читателем в настройках
//! (`language` в `settings.tsv`), иначе окно по списку языков системы (GLib),
//! телефон по `LocaleList`; не подходит ни один — английский. Телефон на
//! Android 13+ хранит выбор читателя у системы («язык приложения»), и он
//! приходит в том же `LocaleList`.
//! cli и корпус язык не ставят: их вывод читают скрипты (`**Score N / 100.**`
//! — `action.yml`), он остаётся английским.
//!
//! Множественное число — правилами CLDR для целых чисел, по форме на язык:
//! у русского их три («1 комментарий», «2 комментария», «5 комментариев»).

use std::collections::HashMap;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicU8, Ordering};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Lang {
    En,
    Ru,
    Es,
}

impl Lang {
    /// Все языки интерфейса; первый — исходный, на нём написан код.
    pub const ALL: [Lang; 3] = [Lang::En, Lang::Ru, Lang::Es];

    /// Код языка — и для переносов (`typeset`), и для `<html lang>`.
    pub fn code(self) -> &'static str {
        match self {
            Lang::En => "en",
            Lang::Ru => "ru",
            Lang::Es => "es",
        }
    }

    /// Язык по коду из `settings.tsv`; чужой код — никакой.
    pub fn from_code(code: &str) -> Option<Lang> {
        Lang::ALL.into_iter().find(|lang| lang.code() == code)
    }

    /// Имя языка на нём самом: в списке его ищут, не зная языка интерфейса.
    pub fn name(self) -> &'static str {
        match self {
            Lang::En => "English",
            Lang::Ru => "Русский",
            Lang::Es => "Español",
        }
    }

    /// Текст каталога; у исходного языка его нет.
    fn source(self) -> Option<&'static str> {
        match self {
            Lang::En => None,
            Lang::Ru => Some(include_str!("../po/ru.po")),
            Lang::Es => Some(include_str!("../po/es.po")),
        }
    }

    /// Номер формы множественного числа для `n` (CLDR, целые).
    pub fn plural(self, n: u64) -> usize {
        match self {
            Lang::En | Lang::Es => usize::from(n != 1),
            Lang::Ru => {
                let (ten, hundred) = (n % 10, n % 100);
                if ten == 1 && hundred != 11 {
                    0
                } else if (2..=4).contains(&ten) && !(12..=14).contains(&hundred) {
                    1
                } else {
                    2
                }
            }
        }
    }

    fn index(self) -> usize {
        Lang::ALL.iter().position(|&lang| lang == self).unwrap_or(0)
    }

    fn catalog(self) -> &'static Catalog {
        static CATALOGS: [OnceLock<Catalog>; Lang::ALL.len()] =
            [const { OnceLock::new() }; Lang::ALL.len()];
        CATALOGS[self.index()].get_or_init(|| self.source().map(parse).unwrap_or_default())
    }
}

static CURRENT: AtomicU8 = AtomicU8::new(0);

/// Язык интерфейса на весь процесс. Зовётся при запуске, до первой страницы.
pub fn set(lang: Lang) {
    CURRENT.store(lang.index() as u8, Ordering::Relaxed);
}

pub fn current() -> Lang {
    Lang::ALL
        .get(CURRENT.load(Ordering::Relaxed) as usize)
        .copied()
        .unwrap_or(Lang::En)
}

/// Первый из языков, которые хочет система, — если он у нас есть; иначе
/// английский. Имена — как их дают системы: `ru_RU.UTF-8`, `ru-RU`, `ru`,
/// `C`, `sr@latin`.
pub fn pick<'a>(wanted: impl IntoIterator<Item = &'a str>) -> Lang {
    wanted
        .into_iter()
        .find_map(|name| {
            let base = name
                .split(['.', '@', '_', '-'])
                .next()
                .unwrap_or_default()
                .to_ascii_lowercase();
            Lang::ALL.into_iter().find(|lang| lang.code() == base)
        })
        .unwrap_or(Lang::En)
}

/// Перевод строки на язык интерфейса.
pub fn tr(english: &'static str) -> &'static str {
    tr_in(current(), english)
}

pub fn tr_in(lang: Lang, english: &'static str) -> &'static str {
    lang.catalog()
        .get(english)
        .and_then(|forms| forms.first())
        .map_or(english, String::as_str)
}

/// Перевод с уточнением смысла (`msgctxt`): одно английское слово бывает
/// двумя русскими — «Back» кнопки и «Back» как сторона.
pub fn trc(context: &'static str, english: &'static str) -> &'static str {
    current()
        .catalog()
        .get(&format!("{context}\u{4}{english}"))
        .and_then(|forms| forms.first())
        .map_or(english, String::as_str)
}

/// Число со словом: `one` — английская форма для единицы, `other` — для
/// прочих; `{n}` в строке заменяется числом.
pub fn trn(one: &'static str, other: &'static str, n: u64) -> String {
    trn_in(current(), one, other, n)
}

pub fn trn_in(lang: Lang, one: &'static str, other: &'static str, n: u64) -> String {
    let form = lang
        .catalog()
        .get(one)
        .and_then(|forms| forms.get(lang.plural(n)))
        .map(String::as_str)
        .unwrap_or(if n == 1 { one } else { other });
    form.replace("{n}", &n.to_string())
}

/// Подставить значения на место `{имя}`. Переводчик волен переставить
/// их в фразе — потому имена, а не порядок.
pub fn fill(template: &str, values: &[(&str, &str)]) -> String {
    let mut out = template.to_owned();
    for (name, value) in values {
        out = out.replace(&format!("{{{name}}}"), value);
    }
    out
}

/// Отметка «перевести»: строка, которая переводится не на месте, а позже
/// через `tr` (константы, таблицы). Сама ничего не делает — её видит
/// `po/update.py`, как `N_()` в gettext.
pub const fn marked(english: &'static str) -> &'static str {
    english
}

/// Каталог языка целиком — телефону: Kotlin переводит свои строки сам,
/// не спрашивая ядро о каждой. Ключ с контекстом — `контекст\u{4}строка`.
pub fn entries(lang: Lang) -> impl Iterator<Item = (&'static str, &'static [String])> {
    lang.catalog()
        .iter()
        .map(|(key, forms)| (key.as_str(), forms.as_slice()))
}

/// Ключ → формы перевода (у простой строки одна).
type Catalog = HashMap<String, Vec<String>>;

/// Разбор каталога gettext. Каталог свой и вшит в бинарник, так что
/// разбор простой: то, чего он не понимает, пропускается. Пустой перевод
/// и помеченный `#, fuzzy` — не перевод: остаётся английский.
fn parse(text: &str) -> Catalog {
    #[derive(Default)]
    struct Entry {
        context: Option<String>,
        id: String,
        forms: Vec<String>,
        fuzzy: bool,
    }
    #[derive(Clone, Copy)]
    enum Field {
        Context,
        Id,
        Plural,
        Form(usize),
    }

    fn finish(entry: Entry, catalog: &mut Catalog) {
        if entry.fuzzy || entry.id.is_empty() || entry.forms.iter().any(String::is_empty) {
            return;
        }
        if entry.forms.is_empty() {
            return;
        }
        let key = match entry.context {
            Some(context) => format!("{context}\u{4}{}", entry.id),
            None => entry.id,
        };
        catalog.insert(key, entry.forms);
    }

    let mut catalog = Catalog::new();
    let mut entry = Entry::default();
    let mut field = None;
    let mut started = false;
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(comment) = line.strip_prefix('#') {
            if started {
                finish(std::mem::take(&mut entry), &mut catalog);
                started = false;
                field = None;
            }
            if comment.starts_with(',') && comment.contains("fuzzy") {
                entry.fuzzy = true;
            }
            continue;
        }
        let (keyword, rest) = match line.find(' ') {
            Some(at) if !line.starts_with('"') => (&line[..at], line[at..].trim()),
            _ => ("", line),
        };
        let next = match keyword {
            "" => field,
            "msgctxt" | "msgid"
                if started && field.is_some_and(|f| matches!(f, Field::Form(_))) =>
            {
                finish(std::mem::take(&mut entry), &mut catalog);
                started = false;
                Some(if keyword == "msgctxt" {
                    Field::Context
                } else {
                    Field::Id
                })
            }
            "msgctxt" => Some(Field::Context),
            "msgid" => Some(Field::Id),
            "msgid_plural" => Some(Field::Plural),
            "msgstr" => Some(Field::Form(0)),
            _ => keyword
                .strip_prefix("msgstr[")
                .and_then(|tail| tail.strip_suffix(']'))
                .and_then(|n| n.parse().ok())
                .map(Field::Form),
        };
        let Some(current) = next else {
            continue;
        };
        field = Some(current);
        started = true;
        let value = unquote(rest);
        match current {
            Field::Context => entry.context.get_or_insert_default().push_str(&value),
            Field::Id => entry.id.push_str(&value),
            Field::Plural => {}
            Field::Form(n) => {
                if entry.forms.len() <= n {
                    entry.forms.resize(n + 1, String::new());
                }
                entry.forms[n].push_str(&value);
            }
        }
    }
    if started {
        finish(entry, &mut catalog);
    }
    catalog
}

/// Строка в кавычках gettext → текст.
fn unquote(quoted: &str) -> String {
    let inner = quoted
        .strip_prefix('"')
        .and_then(|rest| rest.strip_suffix('"'))
        .unwrap_or_default();
    let mut out = String::with_capacity(inner.len());
    let mut chars = inner.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match chars.next() {
            Some('n') => out.push('\n'),
            Some('t') => out.push('\t'),
            Some(other) => out.push(other),
            None => {}
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_system_language_is_taken_when_we_have_it() {
        assert_eq!(pick(["ru_RU.UTF-8", "en"]), Lang::Ru);
        assert_eq!(pick(["ru-RU"]), Lang::Ru);
        assert_eq!(pick(["de_DE.UTF-8", "ru", "C"]), Lang::Ru);
        assert_eq!(pick(["es_ES.UTF-8", "en"]), Lang::Es);
        assert_eq!(pick(["es-ES"]), Lang::Es);
        assert_eq!(pick(["de_DE.UTF-8", "C"]), Lang::En);
        assert_eq!(pick(["C"]), Lang::En);
        assert_eq!(pick([]), Lang::En);
    }

    #[test]
    fn russian_has_three_plural_forms() {
        let forms: Vec<usize> = [0, 1, 2, 4, 5, 11, 12, 14, 21, 22, 25, 101, 111]
            .into_iter()
            .map(|n| Lang::Ru.plural(n))
            .collect();
        assert_eq!(forms, [2, 0, 1, 1, 2, 2, 2, 2, 0, 1, 2, 0, 2]);
        assert_eq!(Lang::En.plural(1), 0);
        assert_eq!(Lang::En.plural(0), 1);
    }

    #[test]
    fn a_catalog_is_read_with_contexts_plurals_and_escapes() {
        let catalog = parse(
            r#"
# Шапка
msgid ""
msgstr ""
"Plural-Forms: nplurals=3;\n"

#: src/x.rs
msgid "Reload"
msgstr "Обновить"

msgctxt "side"
msgid "Back"
msgstr "Оборот"

msgid "{n} comment"
msgid_plural "{n} comments"
msgstr[0] "{n} комментарий"
msgstr[1] "{n} комментария"
msgstr[2] "{n} комментариев"

msgid ""
"Two "
"lines\n"
msgstr "Две \"строки\"\n"

#, fuzzy
msgid "Unsure"
msgstr "Неточно"

msgid "Untranslated"
msgstr ""
"#,
        );
        assert_eq!(catalog["Reload"], ["Обновить"]);
        assert_eq!(catalog["side\u{4}Back"], ["Оборот"]);
        assert_eq!(catalog["{n} comment"].len(), 3);
        assert_eq!(catalog["Two lines\n"], ["Две \"строки\"\n"]);
        assert!(!catalog.contains_key("Unsure"));
        assert!(!catalog.contains_key("Untranslated"));
        assert!(!catalog.contains_key(""));
    }

    #[test]
    fn untranslated_words_stay_english() {
        assert_eq!(tr_in(Lang::En, "Reload"), "Reload");
        assert_eq!(
            tr_in(Lang::Ru, "No such words, surely, in the catalog"),
            "No such words, surely, in the catalog"
        );
        assert_eq!(trn_in(Lang::En, "{n} copy", "{n} copies", 3), "3 copies");
    }

    #[test]
    fn the_spanish_catalog_reads() {
        assert!(!Lang::Es.catalog().is_empty());
        assert_eq!(tr_in(Lang::Es, "Reload"), "Recargar");
        assert_eq!(
            trn_in(Lang::Es, "{n} comment", "{n} comments", 1),
            "{n} comentario".replace("{n}", "1")
        );
        assert_eq!(
            trn_in(Lang::Es, "{n} comment", "{n} comments", 5),
            "5 comentarios"
        );
    }

    #[test]
    fn the_russian_catalog_reads() {
        assert!(!Lang::Ru.catalog().is_empty());
        assert_eq!(tr_in(Lang::Ru, "Reload"), "Обновить");
        assert_eq!(
            trn_in(Lang::Ru, "{n} comment", "{n} comments", 22),
            "22 комментария"
        );
        assert_eq!(
            trn_in(Lang::Ru, "{n} comment", "{n} comments", 5),
            "5 комментариев"
        );
        assert_eq!(
            fill("{a} and {b}", &[("b", "2"), ("a", "1")]),
            "1 and 2".to_owned()
        );
    }
}
