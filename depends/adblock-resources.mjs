// Generates adblock Resource entries from uBO's scriptlet modules. Usage: node adblock-resources.mjs <uBlock dir> <output>
import { writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [src, out] = process.argv.slice(2);
const { builtinScriptlets } = await import(pathToFileURL(resolve(src, 'src/js/resources/scriptlets.js')));
const resources = builtinScriptlets.map(s => ({
	name: s.name,
	aliases: s.aliases ?? [],
	kind: { mime: s.name.endsWith('.fn') ? 'fn/javascript' : 'application/javascript' },
	content: Buffer.from(s.fn.toString()).toString('base64'),
	dependencies: s.dependencies ?? [],
	permission: s.requiresTrust ? 1 : 0,
}));
if (resources.length === 0) throw new Error('No scriptlets found');
writeFileSync(out, JSON.stringify(resources));
console.log(`${resources.length} scriptlets`);
