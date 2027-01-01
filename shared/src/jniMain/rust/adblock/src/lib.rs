use std::collections::HashSet;
use std::error::Error;
use std::fs;
use std::sync::{Arc, RwLock};

use adblock::Engine;
use adblock::lists::{FilterSet, ParseOptions};

use adblock::request::Request;
use adblock::resources::{PermissionMask, Resource};
use jni::objects::{JClass, JObjectArray, JString};
use jni::refs::IntoAuto;
use jni::sys::jboolean;
use jni::{Env, EnvUnowned, Outcome};
use serde::Deserialize;

const TRUSTED: u8 = 1;

static ENGINE: RwLock<Option<Arc<Engine>>> = RwLock::new(None);

fn current() -> Option<Arc<Engine>> {
	ENGINE.read().unwrap_or_else(|e| e.into_inner()).clone()
}

// In-flight calls hold their own Arc, so the old engine is freed after the last one finishes.
fn install(engine: Engine) {
	*ENGINE.write().unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(engine));
}

fn parse_resources(json: &str) -> Result<Vec<Resource>, String> {
	serde_json::from_str(json).map_err(|e| e.to_string())
}

fn build_engine(lists: &[String], trusted: &[String], resources: &str) -> Result<Engine, String> {
	let mut set = FilterSet::new(false);
	let mut add = |path: &String, permissions| -> Result<(), String> {
		let text = fs::read_to_string(path).map_err(|e| format!("{path}: {e}"))?;
		set.add_filter_list(text, ParseOptions { permissions, ..Default::default() });
		Ok(())
	};
	lists.iter().try_for_each(|p| add(p, PermissionMask::default()))?;
	trusted.iter().try_for_each(|p| add(p, PermissionMask::from_bits(TRUSTED)))?;
	let mut engine = Engine::new_with_filter_set(set);
	engine.use_resources(parse_resources(resources)?);
	Ok(engine)
}

fn load_engine(data: &[u8], resources: &str) -> Result<Engine, String> {
	let mut engine = Engine::default();
	engine.deserialize(data).map_err(|e| format!("{e:?}"))?;
	engine.use_resources(parse_resources(resources)?);
	Ok(engine)
}

fn is_blocked(engine: &Engine, url: &str, source: &str, kind: &str, method: &str) -> bool {
	Request::new(url, source, kind, method).is_ok_and(|r| engine.check_network_request(&r).should_block())
}

#[derive(Deserialize)]
struct Hidden {
	classes: Vec<String>,
	ids: Vec<String>,
	exceptions: HashSet<String>,
}

fn hidden_selectors(engine: &Engine, request: &str) -> Result<String, String> {
	let h: Hidden = serde_json::from_str(request).map_err(|e| e.to_string())?;
	serde_json::to_string(&engine.hidden_class_id_selectors(&h.classes, &h.ids, &h.exceptions)).map_err(|e| e.to_string())
}

fn guard<'a, T: Default>(name: &str, env: &mut EnvUnowned<'a>, f: impl FnOnce(&mut Env<'a>) -> Result<T, Box<dyn Error>>) -> T {
	match env.with_env(f).into_outcome() {
		Outcome::Ok(v) => v,
		Outcome::Err(e) => {
			eprintln!("adblock {name}: {e}");
			T::default()
		}
		Outcome::Panic(_) => {
			eprintln!("adblock {name}: panic");
			T::default()
		}
	}
}

fn texts(env: &mut Env, a: &JObjectArray<JString>) -> jni::errors::Result<Vec<String>> {
	// Freed per item: a long rule list would overflow the local reference table.
	(0..a.len(env)?).map(|i| a.get_element(env, i)?.auto().try_to_string(env)).collect()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_build<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, lists: JObjectArray<'a, JString<'a>>, trusted: JObjectArray<'a, JString<'a>>, resources: JString<'a>,
) -> jboolean {
	guard("build", &mut env, |env| {
		let (l, t, r) = (texts(env, &lists)?, texts(env, &trusted)?, resources.try_to_string(env)?);
		install(build_engine(&l, &t, &r)?);
		Ok(true)
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_load<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, path: JString<'a>, resources: JString<'a>,
) -> jboolean {
	guard("load", &mut env, |env| {
		let (p, r) = (path.try_to_string(env)?, resources.try_to_string(env)?);
		install(load_engine(&fs::read(&p)?, &r)?);
		Ok(true)
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_save<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, path: JString<'a>,
) -> jboolean {
	guard("save", &mut env, |env| {
		let p = path.try_to_string(env)?;
		let engine = current().ok_or("no engine")?;
		let tmp = format!("{p}.tmp");
		fs::write(&tmp, engine.serialize()).and_then(|_| fs::rename(&tmp, &p))?;
		Ok(true)
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_blocked<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, url: JString<'a>, source: JString<'a>, kind: JString<'a>, method: JString<'a>,
) -> jboolean {
	guard("blocked", &mut env, |env| {
		let Some(engine) = current() else { return Ok(false) };
		let (u, s, k, m) = (url.try_to_string(env)?, source.try_to_string(env)?, kind.try_to_string(env)?, method.try_to_string(env)?);
		Ok(is_blocked(&engine, &u, &s, &k, &m))
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_cosmetics<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, url: JString<'a>,
) -> JString<'a> {
	guard("cosmetics", &mut env, |env| {
		let u = url.try_to_string(env)?;
		let engine = current().ok_or("no engine")?;
		Ok(env.new_string(serde_json::to_string(&engine.url_cosmetic_resources(&u))?)?)
	})
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_aap_fermata_web_AdBlockJni_hidden<'a>(
	mut env: EnvUnowned<'a>, _: JClass<'a>, request: JString<'a>,
) -> JString<'a> {
	guard("hidden", &mut env, |env| {
		let r = request.try_to_string(env)?;
		let engine = current().ok_or("no engine")?;
		Ok(env.new_string(hidden_selectors(&engine, &r)?)?)
	})
}

#[cfg(test)]
mod tests {
	use super::*;
	use std::thread;

	const PAGE: &str = "https://example.com/";
	const RESOURCES: &str = r#"[{"name":"log.js","aliases":[],"kind":{"mime":"application/javascript"},"content":"ZnVuY3Rpb24gbG9nKGEpe2NvbnNvbGUubG9nKGEpfQ==","dependencies":[],"permission":0}]"#;
	const RULES: &str = "||ads.test^\n@@||ads.test/ok^\n##.banner\nexample.com##.local\nexample.com##+js(log, hi)\n";

	fn engine() -> Engine {
		let dir = std::env::temp_dir().join(format!("adblock-test-{}-{:?}", std::process::id(), thread::current().id()));
		fs::create_dir_all(&dir).unwrap();
		let list = dir.join("list.txt");
		fs::write(&list, RULES).unwrap();
		build_engine(&[list.to_str().unwrap().into()], &[], RESOURCES).unwrap()
	}

	#[test]
	fn blocks_and_honours_exceptions() {
		let e = engine();
		assert!(is_blocked(&e, "https://ads.test/x.js", PAGE, "script", "GET"));
		assert!(!is_blocked(&e, "https://ads.test/ok", PAGE, "script", "GET"));
		assert!(!is_blocked(&e, "https://fine.test/x.js", PAGE, "script", "GET"));
		assert!(!is_blocked(&e, "not a url", PAGE, "script", "GET"));
	}

	#[test]
	fn returns_cosmetics_and_scriptlets() {
		let c = engine().url_cosmetic_resources(PAGE);
		assert!(c.hide_selectors.contains(".local"));
		assert!(c.injected_script.contains("log(\"hi\")"), "{}", c.injected_script);
		let h = hidden_selectors(&engine(), r#"{"classes":["banner"],"ids":[],"exceptions":[]}"#).unwrap();
		assert_eq!(h, r#"[".banner"]"#);
	}

	#[test]
	fn assembles_bundled_scriptlets() {
		let mut e = Engine::new_with_list_text("example.com##+js(set-constant, adsOff, true)\n");
		e.use_resources(parse_resources(include_str!("../../../../commonMain/composeResources/files/adblock-resources.json")).unwrap());
		let script = e.url_cosmetic_resources(PAGE).injected_script;
		assert!(script.contains("function safeSelf"), "missing dependency");
		assert!(script.contains("adsOff"), "missing invocation");
	}

	#[test]
	fn round_trips() {
		let loaded = load_engine(&engine().serialize(), RESOURCES).unwrap();
		assert!(is_blocked(&loaded, "https://ads.test/x.js", PAGE, "script", "GET"));
		assert!(loaded.url_cosmetic_resources(PAGE).injected_script.contains("log("));
		assert!(load_engine(b"junk", RESOURCES).is_err());
	}

	#[test]
	fn checks_concurrently() {
		let e = Arc::new(engine());
		let threads: Vec<_> = (0..8).map(|_| {
			let e = e.clone();
			thread::spawn(move || (0..1000).for_each(|_| assert!(is_blocked(&e, "https://ads.test/x.js", PAGE, "script", "GET"))))
		}).collect();
		threads.into_iter().for_each(|t| t.join().unwrap());
	}
}
