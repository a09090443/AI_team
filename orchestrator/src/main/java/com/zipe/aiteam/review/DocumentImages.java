package com.zipe.aiteam.review;

import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.workspace.WorkspaceManager;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.util.zip.CRC32;

/** 僅限管理者逐檔指定的文件插圖。用 Git mode、blob 與 PNG 結構核對，不能靠副檔名或模型自陳。 */
public final class DocumentImages {
    private DocumentImages() {}
    private static final int MAX=10*1024*1024;
    static void validate(List<String> paths) {
        if (paths==null) return;
        if (paths.size()>30) throw new IllegalArgumentException("文件附圖上限 30");
        for (String p:paths) {
            PathRules.validate(p);
            if (!p.matches("(?:[\\w-]+/)+[\\w.-]+\\.png") || !Collections.disjoint(Arrays.asList(p.split("/")),Set.of("src","gradle")))
                throw new IllegalArgumentException("文件附圖限指定目錄下單一 PNG，不含 src 或萬用字元");
        }
    }
    public static boolean allowed(FlowRun f, List<String> text, List<String> changed) {
        if (DocOnlyChanges.qualifies(text,changed)) return true;
        var p=RequirementReview.policy(f.snapshot.definition());
        var baseline=Traceability.baseline(f);
        return p!=null && p.documentImages()!=null && f.requirementSeal!=null && baseline!=null
                && text!=null && !text.isEmpty() && f.snapshot.definition().project().verification().allowDocumentPlan()
                && baseline.path("delivery_checks").isArray() && !baseline.path("delivery_checks").isEmpty()
                && java.util.stream.StreamSupport.stream(baseline.path("delivery_checks").spliterator(),false)
                        .allMatch(c -> c.path("operations").isArray() && c.path("operations").isEmpty())
                && f.requirementSeal.baseline().equals(Traceability.digest(baseline))
                && "light".equals(baseline.path("route").asText()) && changed!=null && !changed.isEmpty()
                && changed.stream().allMatch(path -> p.documentImages().contains(path)
                        || DocOnlyChanges.qualifies(text,List.of(path)));
    }
    public static boolean verified(FlowRun f, List<String> text, List<String> changed,
                                   WorkspaceManager ws,String id,String head) {
        if (DocOnlyChanges.qualifies(text,changed)) return true;
        if (!allowed(f,text,changed) || id==null) return false;
        try {
            if (!head.equals(ws.headSha(id)) || !ws.clean(id) || !changed.equals(ws.changedPathsSinceBase(id))) return false;
            var entries=ws.treeEntries(id,head);
            Path root=ws.pathFor(id).toRealPath();
            for (String path:changed) {
                if (DocOnlyChanges.qualifies(text,List.of(path))) continue;
                Path file=root.resolve(path);
                if (!file.toRealPath().equals(file) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                        || Files.size(file)>MAX) return false;
                byte[] bytes;
                try (var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) { bytes=in.readNBytes(MAX+1); }
                if (!valid(bytes)) return false;
                var digest=MessageDigest.getInstance("SHA-1");
                digest.update(("blob "+bytes.length+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                if (!entries.contains("100644 "+HexFormat.of().formatHex(digest.digest(bytes))+"\t"+path)) return false;
            }
            return true;
        } catch(Exception e) { return false; }
    }
    static boolean valid(byte[] bytes) throws IOException {
        if (bytes.length>MAX || bytes.length<45) return false;
        var in=new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readLong()!=0x89504e470d0a1a0aL) return false;
        int count=0;
        while (in.available()>=12 && ++count<=4096) {
            int len=in.readInt(), offset=bytes.length-in.available();
            if (len<0 || len>in.available()-8) return false;
            int type=in.readInt();
            if (count==1 && (type!=0x49484452 || len!=13)) return false;
            CRC32 crc=new CRC32();
            crc.update(bytes,offset,len+4);
            in.skipNBytes(len);
            if (in.readInt()!=(int)crc.getValue()) return false;
            if (type!=0x49454e44) continue;
            if (len!=0 || in.available()!=0) return false;
            var reader=ImageIO.getImageReadersByFormatName("PNG").next();
            try (var image=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                reader.setInput(image,true,true);
                int w=reader.getWidth(0),h=reader.getHeight(0);
                return w>0 && h>0 && w<=8192 && h<=8192 && (long)w*h<=12_000_000 && reader.read(0)!=null;
            } finally { reader.dispose(); }
        }
        return false;
    }
}
