package io.quarkus.subway.cli;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

public class MavenSettings {

    static String readServerPassword(Path settingsPath, String serverId) throws IOException {
        if (!Files.exists(settingsPath)) {
            return null;
        }

        try {
            Document doc = parse(Files.readString(settingsPath));
            Element server = findServer(doc, serverId);
            if (server == null) {
                return null;
            }
            return getChildText(server, "password");
        } catch (Exception e) {
            throw new IOException("Failed to parse " + settingsPath + ": " + e.getMessage(), e);
        }
    }

    static void writeServerPassword(Path settingsPath, String serverId, String password) throws IOException {
        try {
            Document doc;
            if (Files.exists(settingsPath)) {
                doc = parse(Files.readString(settingsPath));
            } else {
                Files.createDirectories(settingsPath.getParent());
                doc = createEmptySettings();
            }

            Element servers = getOrCreateChild(doc, doc.getDocumentElement(), "servers");
            Element server = findServer(doc, serverId);

            if (server != null) {
                setChildText(doc, server, "password", password);
            } else {
                server = doc.createElement("server");
                Element id = doc.createElement("id");
                id.setTextContent(serverId);
                server.appendChild(id);
                Element pw = doc.createElement("password");
                pw.setTextContent(password);
                server.appendChild(pw);
                servers.appendChild(server);
            }

            String xml = serialize(doc);
            Files.writeString(settingsPath, xml);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to update " + settingsPath + ": " + e.getMessage(), e);
        }
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    private static Document createEmptySettings() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.newDocument();
        Element settings = doc.createElement("settings");
        settings.setAttribute("xmlns", "http://maven.apache.org/SETTINGS/1.2.0");
        doc.appendChild(settings);
        return doc;
    }

    private static String serialize(Document doc) throws Exception {
        stripWhitespaceNodes(doc.getDocumentElement());
        TransformerFactory tf = TransformerFactory.newInstance();
        Transformer transformer = tf.newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(doc), new StreamResult(writer));
        return writer.toString();
    }

    private static void stripWhitespaceNodes(Node node) {
        NodeList children = node.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().isBlank()) {
                node.removeChild(child);
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                stripWhitespaceNodes(child);
            }
        }
    }

    private static Element findServer(Document doc, String serverId) {
        NodeList servers = doc.getElementsByTagName("server");
        for (int i = 0; i < servers.getLength(); i++) {
            Element server = (Element) servers.item(i);
            String id = getChildText(server, "id");
            if (serverId.equals(id)) {
                return server;
            }
        }
        return null;
    }

    private static String getChildText(Element parent, String childName) {
        NodeList children = parent.getElementsByTagName(childName);
        if (children.getLength() == 0) {
            return null;
        }
        return children.item(0).getTextContent();
    }

    private static void setChildText(Document doc, Element parent, String childName, String text) {
        NodeList children = parent.getElementsByTagName(childName);
        if (children.getLength() > 0) {
            children.item(0).setTextContent(text);
        } else {
            Element child = doc.createElement(childName);
            child.setTextContent(text);
            parent.appendChild(child);
        }
    }

    private static Element getOrCreateChild(Document doc, Element parent, String childName) {
        NodeList children = parent.getElementsByTagName(childName);
        if (children.getLength() > 0) {
            return (Element) children.item(0);
        }
        Element child = doc.createElement(childName);
        parent.appendChild(child);
        return child;
    }
}
