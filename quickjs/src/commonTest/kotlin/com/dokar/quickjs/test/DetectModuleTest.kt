package com.dokar.quickjs.test

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.moduleLoader
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DetectModuleTest {
    @Test
    fun detectsImportDeclarations() {
        assertTrue(QuickJs.detectModule("""import foo from "foo";"""))
        assertTrue(QuickJs.detectModule("""import { a, b } from "foo";"""))
        assertTrue(QuickJs.detectModule("""import * as foo from "foo";"""))
        assertTrue(QuickJs.detectModule("""import "side-effect";"""))
        assertTrue(QuickJs.detectModule("""import data from "data.json" with { type: "json" };"""))
    }

    @Test
    fun detectsExportDeclarations() {
        assertTrue(QuickJs.detectModule("export const answer = 42;"))
        assertTrue(QuickJs.detectModule("export default 42;"))
        assertTrue(QuickJs.detectModule("export function greet() { return 'hi'; }"))
        assertTrue(QuickJs.detectModule("export { a };"))
        assertTrue(QuickJs.detectModule("""export * from "other";"""))
    }

    @Test
    fun skipsLeadingShebangWhitespaceCommentsAndUnicode() {
        assertTrue(
            QuickJs.detectModule(
                """
                #!/usr/bin/env qjs
                // line comment with unicode 中文 😀
                /* block comment
                   with multiple lines 👩‍💻 */
                export const x = 1;
                """.trimIndent(),
            ),
        )
        assertTrue(QuickJs.detectModule("\uFEFF  \t\r\n import foo from 'foo';"))
        assertTrue(QuickJs.detectModule("\u00A0\u1680\u2000\u200A\u2028\u2029\u202F\u205F\u3000export const x = 1;"))
        assertTrue(QuickJs.detectModule("#!/usr/bin/env qjs 😀\nimport 'mod';"))
        assertTrue(QuickJs.detectModule("#!/usr/bin/env qjs\u2028export const x = 1;"))
        assertTrue(QuickJs.detectModule("#!/usr/bin/env qjs\u2029import foo from 'foo';"))
        assertTrue(QuickJs.detectModule("#!/usr/bin/env qjs\u0000ignored\nexport const x = 1;"))
        assertTrue(QuickJs.detectModule("/**/export const x = 1;"))
    }

    @Test
    fun returnsFalseForNonModulesAndHeuristicLimits() {
        assertFalse(QuickJs.detectModule(""))
        assertFalse(QuickJs.detectModule("   \n\t\u000B\u000C  "))
        assertFalse(QuickJs.detectModule("// just a comment\n/* another */"))
        assertFalse(QuickJs.detectModule("/*"))
        assertFalse(QuickJs.detectModule("/*/"))
        assertFalse(QuickJs.detectModule("/* unterminated export const x = 1;"))
        assertFalse(QuickJs.detectModule("/* \u0000 */ export const x = 1;"))
        assertFalse(QuickJs.detectModule("// comment\u2028export const x = 1;"))
        assertFalse(QuickJs.detectModule("\u180Eexport const x = 1;"))
        assertFalse(QuickJs.detectModule("#!/usr/bin/env qjs\nconst x = 1;"))
        assertFalse(QuickJs.detectModule(" #!/usr/bin/env qjs\nexport const x = 1;"))
        assertFalse(QuickJs.detectModule("1 + 2"))
        assertFalse(QuickJs.detectModule("const x = 1;"))
        assertFalse(QuickJs.detectModule("""import("dynamic");"""))
        assertFalse(QuickJs.detectModule("""import /* comment */ ("dynamic");"""))
        assertFalse(QuickJs.detectModule("import.meta.url"))
        assertFalse(QuickJs.detectModule("import // comment\n .meta.url"))
        assertFalse(QuickJs.detectModule("imported();"))
        assertFalse(QuickJs.detectModule("import_foo();"))
        assertFalse(QuickJs.detectModule("import\$();"))
        assertFalse(QuickJs.detectModule("import\u200C();"))
        assertFalse(QuickJs.detectModule("import\u200D();"))
        assertFalse(QuickJs.detectModule("importα();"))
        assertFalse(QuickJs.detectModule("import\uD800\uDC00"))
        assertFalse(QuickJs.detectModule("exported = 1;"))
        assertFalse(QuickJs.detectModule("export\u200C = 1;"))
        assertFalse(QuickJs.detectModule("exportα = 1;"))
        assertFalse(QuickJs.detectModule("export\uD800\uDC00"))
        assertFalse(QuickJs.detectModule("\\u0069mport foo from 'foo';"))
        assertFalse(QuickJs.detectModule("\\u0065xport const x = 1;"))
        assertFalse(QuickJs.detectModule("const x = 1; export { x };"))
        assertFalse(QuickJs.detectModule("\u0000export const x = 1;"))
        assertTrue(QuickJs.detectModule("import"))
        assertTrue(QuickJs.detectModule("export"))
        assertTrue(QuickJs.detectModule("import😀"))
        assertTrue(QuickJs.detectModule("export😀"))
        assertTrue(QuickJs.detectModule("import\u0000.meta"))
        assertTrue(QuickJs.detectModule("import\uD800"))
        assertTrue(QuickJs.detectModule("export\uD800"))
    }

    @Test
    fun integratesWithEvaluateAndCompile() = runTest {
        val scriptCode = "1 + 2"
        val moduleCode = """
            import { value } from "answer";
            capture(value);
        """.trimIndent()

        assertFalse(QuickJs.detectModule(scriptCode))
        assertTrue(QuickJs.detectModule(moduleCode))

        val loader = moduleLoader {
            load { name, _ ->
                if (name == "answer") ModuleContent.Source("export const value = 42;") else null
            }
        }

        quickJs(moduleLoader = loader) {
            var captured: Int? = null
            function<Int, Unit>("capture") { captured = it }

            assertEquals(3, evaluate<Int>(scriptCode, asModule = QuickJs.detectModule(scriptCode)))

            val bytecode = compile(
                code = moduleCode,
                filename = "entry.js",
                asModule = QuickJs.detectModule(moduleCode),
            )
            evaluate<Any?>(bytecode)
            assertEquals(42, captured)
        }
    }
}
