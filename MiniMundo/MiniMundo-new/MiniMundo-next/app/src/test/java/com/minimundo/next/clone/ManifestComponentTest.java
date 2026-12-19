package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.File;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** 防止普通 Service 被系统专用 JobService 绑定权限拦截。 */
public class ManifestComponentTest {

    private static final String ANDROID = "http://schemas.android.com/apk/res/android";

    /** Gradle 单测的工作目录是模块目录（app/），IDE 里可能是工程根目录。 */
    private static File locateManifest() {
        String[] candidates = {
                "src/main/AndroidManifest.xml",
                "app/src/main/AndroidManifest.xml",
                "../app/src/main/AndroidManifest.xml",
        };
        for (String candidate : candidates) {
            File file = new File(System.getProperty("user.dir"), candidate);
            if (file.isFile()) {
                return file;
            }
        }
        throw new AssertionError("AndroidManifest.xml not found from "
                + System.getProperty("user.dir"));
    }

    @Test
    public void onlyJobStubsRequireBindJobService() throws Exception {
        File manifest = locateManifest();
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        Document doc = factory.newDocumentBuilder().parse(manifest);
        if (doc.getElementsByTagName("manifest").getLength() == 0) {
            throw new AssertionError("AndroidManifest not parsed: " + manifest.getAbsolutePath());
        }
        NodeList services = doc.getElementsByTagName("service");
        int ordinary = 0;
        int jobs = 0;
        for (int i = 0; i < services.getLength(); i++) {
            Element service = (Element) services.item(i);
            String name = service.getAttributeNS(ANDROID, "name");
            String permission = service.hasAttributeNS(ANDROID, "permission")
                    ? service.getAttributeNS(ANDROID, "permission") : null;
            if (name.startsWith(".clone.CloneStubJobService")) {
                jobs++;
                assertEquals("android.permission.BIND_JOB_SERVICE", permission);
            } else if (name.startsWith(".clone.CloneStubService")) {
                ordinary++;
                assertNull(permission);
            }
        }
        assertEquals(4, ordinary);
        assertEquals(8, jobs);
    }
}
