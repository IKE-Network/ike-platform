package network.ike.plugin.ws.preflight;

import org.apache.maven.api.plugin.MojoException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The version properties a working set declares as test data, and the check
 * that a property so declared is used for nothing else
 * (IKE-Network/ike-issues#1280).
 *
 * <p>A knowledge base that a member's tests load can be built with that same
 * member, so neither can release first. The working set may therefore release
 * while its tests load a SNAPSHOT of the knowledge base, provided nothing it
 * ships refers to one. The workspace root POM names the properties:
 *
 * <pre>{@code
 * <properties>
 *     <ike.release.testDataProperties>my-kb.version,other-kb.version</ike.release.testDataProperties>
 * </properties>
 * }</pre>
 *
 * <p>The declaration alone exempts nothing. Every use of the property in the
 * declaring member's POMs must be one of:
 *
 * <ul>
 *   <li>the version of a {@code test}-scoped dependency; or</li>
 *   <li>the configuration of a {@code maven-dependency-plugin} execution bound
 *       to {@code generate-test-resources} or {@code process-test-resources}.</li>
 * </ul>
 *
 * <p>Any other use (a dependency of another scope, dependency management, a
 * plugin version, another property's value) keeps the release refused. Where
 * a copy puts its files is not checked: it must be a test directory.
 */
final class TestDataProperties {

    /** The workspace root POM property that names the test-data properties, separated by commas. */
    static final String DECLARATION = "ike.release.testDataProperties";

    private static final Set<String> TEST_RESOURCE_PHASES =
            Set.of("generate-test-resources", "process-test-resources");

    private TestDataProperties() {}

    /**
     * The property names the workspace root POM declares as test data. Read
     * from the POM rather than taken as a goal parameter, so that the
     * declaration is always committed with the release it applies to.
     *
     * @param workspaceRoot the workspace root directory
     * @return the declared names, in order; empty when there is no root POM
     *         or no declaration
     * @throws MojoException if the root POM cannot be parsed
     */
    static Set<String> declared(File workspaceRoot) {
        Set<String> names = new LinkedHashSet<>();
        File pom = new File(workspaceRoot, "pom.xml");
        if (!pom.isFile()) return names;
        Element properties = child(parse(pom).getDocumentElement(), "properties");
        String value = properties == null ? null : childText(properties, DECLARATION);
        if (value == null) return names;
        for (String name : value.split(",")) {
            if (!name.isBlank()) names.add(name.strip());
        }
        return names;
    }

    /**
     * The uses of a property that are not test data.
     *
     * @param poms     every POM of the member that declares the property
     * @param property the property name
     * @return one description per such use, naming the POM's directory-relative
     *         element path; empty when every use is test data
     * @throws MojoException if a POM cannot be parsed
     */
    static List<String> otherUses(List<File> poms, String property) {
        List<String> uses = new ArrayList<>();
        for (File pom : poms) {
            collect(parse(pom).getDocumentElement(), "${" + property + "}", uses);
        }
        return uses;
    }

    private static void collect(Element element, String reference, List<String> uses) {
        boolean used = false;
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            used |= attributes.item(i).getNodeValue().contains(reference);
        }
        StringBuilder text = new StringBuilder();
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element nested) {
                collect(nested, reference, uses);
            } else if (n.getNodeType() == Node.TEXT_NODE
                    || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                text.append(n.getNodeValue());
            }
        }
        used |= text.indexOf(reference) >= 0;
        if (used && !isTestDependencyVersion(element) && !isTestResourceCopy(element)) {
            uses.add(path(element));
        }
    }

    private static boolean isTestDependencyVersion(Element element) {
        Element dependency = parent(element);
        if (!"version".equals(element.getLocalName()) || dependency == null
                || !"dependency".equals(dependency.getLocalName())) {
            return false;
        }
        Element owner = parent(parent(dependency));
        return owner != null
                && Set.of("project", "profile").contains(owner.getLocalName())
                && "test".equals(childText(dependency, "scope"));
    }

    private static boolean isTestResourceCopy(Element element) {
        boolean inConfiguration = false;
        for (Element e = element; e != null; e = parent(e)) {
            if ("configuration".equals(e.getLocalName())) {
                inConfiguration = true;
            } else if ("execution".equals(e.getLocalName())) {
                Element plugin = parent(parent(e));
                String phase = childText(e, "phase");
                return inConfiguration && plugin != null
                        && "maven-dependency-plugin".equals(childText(plugin, "artifactId"))
                        && phase != null && TEST_RESOURCE_PHASES.contains(phase);
            }
        }
        return false;
    }

    private static String path(Element element) {
        Element holder = element;
        while (holder != null
                && !Set.of("dependency", "plugin", "artifactItem", "parent")
                        .contains(holder.getLocalName())) {
            holder = parent(holder);
        }
        StringBuilder path = new StringBuilder(element.getLocalName());
        for (Element e = parent(element); e != null && parent(e) != null; e = parent(e)) {
            path.insert(0, e.getLocalName() + "/");
        }
        String artifactId = holder == null ? null : childText(holder, "artifactId");
        return artifactId == null ? path.toString() : path + " [" + artifactId + "]";
    }

    private static Element parent(Element element) {
        return element != null && element.getParentNode() instanceof Element e ? e : null;
    }

    private static Element child(Element element, String name) {
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && name.equals(e.getLocalName())) return e;
        }
        return null;
    }

    private static String childText(Element element, String name) {
        Element child = child(element, name);
        return child == null ? null : child.getTextContent().strip();
    }

    private static Document parse(File pom) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return factory.newDocumentBuilder().parse(pom);
        } catch (IOException | SAXException | ParserConfigurationException e) {
            throw new MojoException("Failed to parse " + pom + ": " + e.getMessage(), e);
        }
    }
}
