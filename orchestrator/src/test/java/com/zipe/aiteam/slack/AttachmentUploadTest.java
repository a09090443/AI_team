package com.zipe.aiteam.slack;

import com.slack.api.methods.MethodsClient;
import com.slack.api.RequestConfigurator;
import com.slack.api.methods.request.files.FilesUploadV2Request;
import com.slack.api.methods.response.files.FilesUploadV2Response;
import com.zipe.aiteam.flow.Attachments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AttachmentUploadTest {
    @TempDir Path tmp;

    @SuppressWarnings("unchecked")
    @Test void exactApprovalBindsDestinationMetadataAndBytes() throws Exception {
        var path=Files.writeString(tmp.resolve("check.txt"),"public sample");
        var batch=List.of(new Attachments.Candidate(path,"check.txt","結果"));
        var client=mock(MethodsClient.class);
        assertThat(AttachmentRelease.send(tmp,client,"C","T",batch)).isEqualTo(SlackNotifier.RETAINED);
        var digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        var root=Files.createDirectory(tmp.resolve("attachment-approvals"));
        var receipt=root.resolve(digest+".json");
        var policy=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("approved",true)
                .put("sha256",digest).put("reviewer","independent").put("expires",java.time.Instant.now().plusSeconds(360).toString())
                .put("channel","C").put("thread","T").put("name","check.txt").put("title","結果");
        Files.writeString(receipt,policy.toString());
        assertThat(AttachmentRelease.send(tmp,client,"C","other",batch)).isEqualTo(SlackNotifier.RETAINED);
        assertThat(AttachmentRelease.send(tmp,client,"other","T",batch)).isEqualTo(SlackNotifier.RETAINED);
        Files.writeString(path,"changed");
        assertThat(AttachmentRelease.send(tmp,client,"C","T",batch)).isEqualTo(SlackNotifier.RETAINED);
        verifyNoInteractions(client);
        Files.writeString(path,"public sample");
        var ok=new FilesUploadV2Response();ok.setOk(true);
        when(client.filesUploadV2(any(RequestConfigurator.class))).thenAnswer(call->{
            Files.writeString(path,"changed after approval");
            RequestConfigurator<FilesUploadV2Request.FilesUploadV2RequestBuilder> cfg=call.getArgument(0);
            var item=cfg.configure(FilesUploadV2Request.builder()).build().getUploadFiles().getFirst();
            assertThat(Files.readString(item.getFile().toPath())).isEqualTo("public sample");
            return ok;
        });
        assertThat(AttachmentRelease.send(tmp,client,"C","T",batch)).isNull();
        Files.writeString(receipt,policy.put("expires","2020-01-01T00:00:00Z").toString());
        Files.writeString(path,"public sample");
        assertThat(AttachmentRelease.send(tmp,client,"C","T",batch)).isEqualTo(SlackNotifier.RETAINED);
        try(var rows=Files.list(root)) { assertThat(rows.toList()).containsExactly(receipt); }
    }

    @Test void uploadsIntoThreadWithoutFilesRead() throws Exception {
        Path file = Files.writeString(tmp.resolve("a.csv"), "1");
        MethodsClient client = mock(MethodsClient.class);
        FilesUploadV2Response ok = new FilesUploadV2Response();
        ok.setOk(true);
        var captured = new FilesUploadV2Request[1];
        when(client.filesUploadV2(any(RequestConfigurator.class))).thenAnswer(call -> {
            RequestConfigurator<FilesUploadV2Request.FilesUploadV2RequestBuilder> configure = call.getArgument(0);
            captured[0] = configure.configure(FilesUploadV2Request.builder()).build();
            return ok;
        });
        assertThat(SlackNotifier.upload(client, "C1", "171.1", List.of(new Attachments.Candidate(file, "a.csv", "月報")))).isNull();
        assertThat(captured[0].getChannel()).isEqualTo("C1");
        assertThat(captured[0].getThreadTs()).isEqualTo("171.1");
        assertThat(captured[0].isRequestFileInfo()).isFalse();
        assertThat(captured[0].getUploadFiles()).singleElement().satisfies(f -> {
            assertThat(f.getFilename()).isEqualTo("a.csv");
            assertThat(f.getTitle()).isEqualTo("月報");
        });
    }

    @SuppressWarnings("unchecked")
    @Test void returnsSlackErrorInsteadOfThrowing() throws Exception {
        MethodsClient client = mock(MethodsClient.class);
        FilesUploadV2Response failed = new FilesUploadV2Response();
        failed.setOk(false);
        failed.setError("missing_scope");
        when(client.filesUploadV2(any(RequestConfigurator.class))).thenReturn(failed);
        assertThat(SlackNotifier.upload(client, "C1", "1.1", List.of(new Attachments.Candidate(tmp.resolve("x"), "x", "x"))))
                .isEqualTo("missing_scope");
        when(client.filesUploadV2(any(RequestConfigurator.class))).thenThrow(new java.io.IOException("連線中斷"));
        assertThat(SlackNotifier.upload(client, "C1", "1.1", List.of(new Attachments.Candidate(tmp.resolve("x"), "x", "x"))))
                .contains("連線中斷");
    }
}
