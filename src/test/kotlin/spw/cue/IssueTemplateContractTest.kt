package spw.cue

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test

class IssueTemplateContractTest {
    @Test fun projectHomePagesLinkTheReportFormWithoutListingIndividualIssues() {
        for (name in listOf("README.md", "README_EN.md")) {
            val text = Files.readString(Path.of("docs", name))
            assertTrue(name, "/issues/new" in text)
            assertFalse(name, Regex("""/issues/\d+|(?<!\w)#\d+\b""").containsMatchIn(text))
        }
    }

    @Test fun latestReleaseLivesInReadmesAndHistoryContainsOnlyOlderVersions() {
        val version = checkNotNull(System.getProperty("cue.releasedVersion"))
        val versionNumber = """(v\d+\.\d+\.\d+)"""
        val packagePath = Regex("""`build/libs/CUE_for_Salt_Player_${versionNumber}\.spmod`""")
        val readmes = mapOf(
            "README.md" to listOf(
                Regex("""(?m)^\*\*当前版本 $versionNumber · .+\*\*$"""),
                Regex("""(?m)^\| 平台 \| 渠道 \| 椒盐版本 \| $versionNumber 验证结果 \|$""")
            ),
            "README_EN.md" to listOf(
                Regex("""(?m)^\*\*Current version $versionNumber · .+\*\*$"""),
                Regex("""(?m)^\| Platform \| Distribution channel \| Salt Player version \| $versionNumber verification \|$""")
            )
        )
        fun checkVersion(path: Path, patterns: List<Regex>) {
            val contents = Files.readString(path)
            for (pattern in patterns) {
                val versions = pattern.findAll(contents).map { it.groupValues[1] }.toList()
                assertEquals("$path version mismatch for $pattern", listOf("v$version"), versions)
            }
        }
        for ((name, patterns) in readmes) {
            checkVersion(Path.of("docs", name), patterns + packagePath)
        }
        checkVersion(Path.of(".github/ISSUE_TEMPLATE/问题反馈-bug-report.yml"),
            listOf(Regex("""(?m)^\s+placeholder: 例如 / e\.g\. $versionNumber$""")))
        for (name in listOf("CHANGELOG.md", "CHANGELOG_EN.md")) {
            assertFalse("Latest version must not be duplicated in $name",
                Regex("(?m)^## v${Regex.escape(version)}(?:[ \\t]|$)").containsMatchIn(Files.readString(Path.of("docs", name))))
        }
    }

    @Test fun platformAndPreflightFieldsRemainCheckboxes() {
        val file = Files.readString(Path.of(".github/ISSUE_TEMPLATE/问题反馈-bug-report.yml"))
        val fields = Regex("(?m)^  - type: ").split(file).drop(1)
        for (id in listOf("affected-platform", "checklist")) {
            val field = fields.single { Regex("(?m)^    id: $id$").containsMatchIn(it) }
            assertEquals("$id must support checkboxes", "checkboxes", field.lineSequence().first().trim())
        }
        val platform = fields.single { it.contains("id: affected-platform") }
        assertTrue(platform.contains("Windows · 微软商店 / Windows · Microsoft Store"))
        assertTrue(platform.contains("Windows · Steam"))
        assertTrue(platform.contains("Linux · Steam"))
    }

    @Test fun releaseGuidesExplainHowToViewCopyAndSubmitDiagnostics() {
        val guides = mapOf(
            "README.md" to "如何查看、复制和提交诊断报告",
            "README_EN.md" to "How to view, copy and submit diagnostic reports"
        )
        val labels = listOf("复制多选与随机记录","复制诊断摘要","复制原生接口报告")
        for ((name, heading) in guides) {
            val text = Files.readString(Path.of("docs", name))
            val guide = text.substringAfter("## $heading\n", "").substringBefore("\n## ")
            for (part in labels + listOf("Ctrl+Alt+U","Ctrl+V","UTF-8",".txt","/issues/new","60",
                    if (name=="README.md") "隐私" else "privacy")) {
                assertTrue("$name missing $part in the reporting section", guide.contains(part))
            }
        }
        val template = Files.readString(Path.of(".github/ISSUE_TEMPLATE/问题反馈-bug-report.yml"))
        for (part in listOf("Ctrl+Alt+U","复制多选与随机记录",".txt","README.md#","README_EN.md#")) {
            assertTrue("Missing reporting help in issue form: $part",template.contains(part))
        }
    }
}
