package com.steadtrack.architecture;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;

/** 在 failsafe 完成后检查 JaCoCo 根节点的 LINE 计数，缺失或空报告同样阻断构建。 */
public final class AggregateCoverageCheck {
    private AggregateCoverageCheck() {}

    public static void main(String[] args) throws Exception {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try (var input = Files.newInputStream(Path.of(args[0]))) {
            var xml = factory.createXMLStreamReader(input);
            int depth = 0;
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.END_ELEMENT) {
                    depth--;
                } else if (event == XMLStreamConstants.START_ELEMENT && ++depth == 2
                        && "counter".equals(xml.getLocalName())
                        && "LINE".equals(xml.getAttributeValue(null, "type"))) {
                    long covered = Long.parseLong(xml.getAttributeValue(null, "covered"));
                    long total = covered + Long.parseLong(xml.getAttributeValue(null, "missed"));
                    double minimum = Double.parseDouble(args[1]);
                    double ratio = (double) covered / total;
                    System.out.printf("JaCoCo aggregate LINE %d/%d (%.3f%%), minimum %.0f%%%n",
                            covered, total, ratio * 100, minimum * 100);
                    if (total == 0 || ratio < minimum) {
                        throw new IllegalStateException("Insufficient aggregate line coverage");
                    }
                    return;
                }
            }
            throw new IllegalStateException("Missing JaCoCo aggregate LINE counter");
        }
    }
}
