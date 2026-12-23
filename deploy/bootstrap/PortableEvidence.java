import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.IndependentVerifier;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.time.Duration;

/** Isolated receipt replay using the operator's trusted application, without Spring startup. */
public class PortableEvidence {
    public static void main(String[] args) throws Exception {
        Path home = Path.of(args[0]);
        var props = new AiTeamProperties() {
            public Path homePath() { return home; }
            public Duration gitTimeout() { return Duration.ofSeconds(30); }
        };
        var mapper = new ObjectMapper();
        ObjectNode data = (ObjectNode) mapper.readTree(System.in);
        // Rebase paths only in the transient replay, never in a task snapshot.
        ((ObjectNode) data.get("snapshot")).put("repository", args[1]);
        FlowRun flow = mapper.treeToValue(data, FlowRun.class);
        var verifier = new IndependentVerifier(props, null, new WorkspaceManager(props));
        boolean passed = flow.independentEvidence.docOnly()
                ? verifier.committedDocuments(flow, flow.publishedHead)
                : verifier.blockingReason(flow, flow.publishedHead) == null;
        if (!passed) System.exit(2);
    }
}
