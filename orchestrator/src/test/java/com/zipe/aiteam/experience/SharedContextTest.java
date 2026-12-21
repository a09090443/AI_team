package com.zipe.aiteam.experience;

import com.zipe.aiteam.flow.TeamDefinition.SkillPolicy;
import java.nio.file.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class SharedContextTest {
    @TempDir Path cwd;
    @Test void indexIsScopedVersionedAndOptional() throws Exception {
        Path memory=Files.createDirectories(cwd.resolve(".ai")).resolve("context.md");
        Files.writeString(memory,"private marker");
        Files.writeString(Files.createDirectories(cwd.resolve(".claude/rules")).resolve("build.md"),"rule");
        Files.writeString(Files.createDirectories(cwd.resolve(".agents/skills/build")).resolve("SKILL.md"),
                "---\nname: build\ndescription: build module\n---\nprivate skill");
        var policy=new SkillPolicy(".agents/skills",false,1);
        var offered=new LinkedHashMap<String,String>();
        String index=SharedContext.index(cwd,policy,offered,true);
        assertThat(index).contains(".ai/context.md @",".claude/rules/build.md @",".agents/skills/build/SKILL.md @")
                .doesNotContain("private marker","private skill","progress.md");
        assertThat(offered).containsOnlyKeys("build");
        Files.writeString(memory,"changed");
        assertThat(SharedContext.index(cwd,policy,new HashMap<>(),true)).isNotEqualTo(index);
        assertThat(SharedContext.index(cwd,null,new HashMap<>(),false)).isEmpty();
        assertThat(SharedContext.index(cwd,null,new HashMap<>(),true)).contains(".ai/context.md").doesNotContain("SKILL.md");
    }
    @Test void onlyListedSuccessfulReadsCount() {
        var events=new SkillReads(cwd,Map.of(".ai/progress.md","test"),Instant.now());
        String event="""
                {"type":"tool_use","part":{"tool":"read","state":{"status":"completed","input":{"filePath":".ai/progress.md"}}}}
                """;
        events.event("opencode",event.replace("completed","error"));
        events.event("opencode",event.replace(".ai/","../"));
        assertThat(events.read).isEmpty();
        events.event("opencode",event);
        assertThat(events.read).containsExactly(".ai/progress.md");
    }
}
