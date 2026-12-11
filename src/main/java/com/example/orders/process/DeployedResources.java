package com.example.orders.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.DecisionRequirements;
import io.camunda.client.api.search.enums.ProcessDefinitionState;
import io.camunda.client.api.search.response.Form;
import io.camunda.client.api.search.response.ProcessDefinition;
import io.camunda.client.api.search.response.UserTask;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * What is deployed in Camunda: every process (BPMN), decision model (DMN) and form with its versions, what
 * each newest version uses, and whether it is still the file this app ships. Somebody who deploys from the
 * Modeler (or the shipping rates editor) puts a newer version on top of the app's, and new instances use
 * that one. Any version can be read back as the file it was deployed as.
 *
 * <p>Camunda 8.8 has no search for forms: a form is found through the user tasks that used it.
 */
@Service
public class DeployedResources {

  public enum Type {
    PROCESS("bpmn"), DECISION("dmn"), FORM("form");

    private final String extension;

    Type(String extension) {
      this.extension = extension;
    }
  }

  /** The newest version against the file this app ships. */
  public enum Match {
    /** The newest version is the app's file. */
    SAME,
    /** The app's file is an older version; something else was deployed after it. */
    OLDER,
    /** None of the versions compared is the app's file. */
    DIFFERENT,
    /** The app ships no file with this id. */
    NOT_IN_APP,
    /** Camunda offers no way to read the newest version. */
    UNKNOWN
  }

  /** {@code state}: ACTIVE, or what Camunda says about a process that is being deleted. */
  public record Version(int version, long key, String fileName, String versionTag, String state) {}

  /** {@code id} refers to a process, a decision (not its model) or a form. */
  public record Ref(Type type, String id) {}

  /**
   * {@code decisions}: ids of the decisions in a DMN file; {@code uses}: what the newest version calls;
   * {@code usedBy}: ids of the processes whose newest version uses this one; {@code appVersion}: the version
   * that is the app's file (null = none of those compared).
   */
  public record Deployed(Type type, String id, String name, List<Version> versions, List<String> decisions,
      List<Ref> uses, List<String> usedBy, String appFile, Match match, Integer appVersion) {}

  /** {@code more}: there are more versions in Camunda than were read (the oldest are missing). */
  public record Overview(Instant at, List<Deployed> resources, boolean more) {}

  public record File(String name, Type type, String content) {}

  /** A file the app ships. */
  record AppFile(Type type, String id, String name, String content) {}

  private static final Logger LOG = LoggerFactory.getLogger(DeployedResources.class);
  private static final int READ = 1000;
  /** How many older versions are compared with the app's file. */
  static final int COMPARED = 25;

  private final CamundaClient camunda;
  private final ObjectMapper json;
  private final List<AppFile> appFiles;
  /** Contents by key: a deployed version never changes. */
  private final Map<Long, String> contents = new ConcurrentHashMap<>();
  /** Forms by form key, as the user tasks returned them. */
  private final Map<Long, Form> forms = new ConcurrentHashMap<>();

  public DeployedResources(CamundaClient camunda, ObjectMapper json) {
    this.camunda = camunda;
    this.json = json;
    this.appFiles = appFiles(json);
  }

  public Overview overview() {
    var processes = camunda.newProcessDefinitionSearchRequest()
        .sort(s -> s.processDefinitionKey().desc()).page(p -> p.limit(READ)).send().join();
    var models = camunda.newDecisionRequirementsSearchRequest()
        .sort(s -> s.decisionRequirementsKey().desc()).page(p -> p.limit(READ)).send().join();

    List<Deployed> found = new ArrayList<>();
    Map<String, List<ProcessDefinition>> byProcess = new TreeMap<>();
    processes.items().forEach(d -> byProcess.computeIfAbsent(d.getProcessDefinitionId(), k -> new ArrayList<>()).add(d));
    byProcess.forEach((id, all) -> {
      all.sort(Comparator.comparingInt(ProcessDefinition::getVersion).reversed());
      List<Version> versions = all.stream().map(d -> new Version(d.getVersion(), d.getProcessDefinitionKey(),
          d.getResourceName(), d.getVersionTag(), state(d.getState()))).toList();
      found.add(describe(Type.PROCESS, id, all.get(0).getName(), versions));
    });
    Map<String, List<DecisionRequirements>> byModel = new TreeMap<>();
    models.items().forEach(d -> byModel.computeIfAbsent(d.getDmnDecisionRequirementsId(), k -> new ArrayList<>()).add(d));
    byModel.forEach((id, all) -> {
      all.sort(Comparator.comparingInt(DecisionRequirements::getVersion).reversed());
      List<Version> versions = all.stream().map(d -> new Version(d.getVersion(), d.getDecisionRequirementsKey(),
          d.getResourceName(), null, "ACTIVE")).toList();
      found.add(describe(Type.DECISION, id, all.get(0).getDmnDecisionRequirementsName(), versions));
    });
    found.addAll(forms(found));
    return new Overview(Instant.now(), usedBy(found), more(processes.page().totalItems(), processes.items().size())
        || more(models.page().totalItems(), models.items().size()));
  }

  /** One version as the file it was deployed as. */
  public File file(Type type, long key) {
    try {
      return switch (type) {
        case PROCESS -> {
          ProcessDefinition d = camunda.newProcessDefinitionGetRequest(key).send().join();
          yield new File(fileName(d.getProcessDefinitionId(), d.getVersion(), type), type, content(type, key));
        }
        case DECISION -> {
          DecisionRequirements d = camunda.newDecisionRequirementsGetRequest(key).send().join();
          yield new File(fileName(d.getDmnDecisionRequirementsId(), d.getVersion(), type), type, content(type, key));
        }
        case FORM -> {
          if (!forms.containsKey(key)) {
            overview(); // after a restart: look the forms up again
          }
          Form f = forms.get(key);
          if (f == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No form with key " + key + " on a recent task.");
          }
          yield new File(fileName(f.getFormId(), f.getVersion(), type), type, pretty(schema(f)));
        }
      };
    } catch (io.camunda.client.api.command.ProblemException e) {
      if (e.code() == 404) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nothing is deployed with key " + key + ".");
      }
      throw e;
    }
  }

  static String fileName(String id, long version, Type type) {
    return id.replaceAll("[^A-Za-z0-9._-]", "_") + "-v" + version + "." + type.extension;
  }

  private Deployed describe(Type type, String id, String name, List<Version> versions) {
    String newest = null;
    try {
      newest = content(type, versions.get(0).key());
    } catch (RuntimeException e) {
      LOG.warn("Could not read {} {} from Camunda: {}", type, id, e.getMessage());
    }
    AppFile app = appFiles.stream().filter(f -> f.type() == type && f.id().equals(id)).findFirst().orElse(null);
    Integer appVersion = app == null || newest == null ? null : versionOf(app, versions);
    return new Deployed(type, id, name == null || name.isBlank() ? id : name, versions,
        newest == null || type != Type.DECISION ? List.of() : ids(newest, "decision"),
        newest == null || type != Type.PROCESS ? List.of() : uses(newest), List.of(), app == null ? null : app.name(),
        match(app != null, newest != null, appVersion, versions), appVersion);
  }

  static Match match(boolean inApp, boolean readable, Integer appVersion, List<Version> versions) {
    if (!inApp) {
      return Match.NOT_IN_APP;
    }
    if (!readable) {
      return Match.UNKNOWN;
    }
    return appVersion == null ? Match.DIFFERENT
        : appVersion == versions.get(0).version() ? Match.SAME : Match.OLDER;
  }

  /** The newest version that has the same content as the app's file. */
  private Integer versionOf(AppFile app, List<Version> versions) {
    for (Version v : versions.subList(0, Math.min(COMPARED, versions.size()))) {
      try {
        if (same(app.type(), app.content(), content(app.type(), v.key()))) {
          return v.version();
        }
      } catch (RuntimeException e) {
        LOG.debug("Could not read version {} of {}: {}", v.version(), app.id(), e.getMessage());
      }
    }
    return null;
  }

  /** Line ends don't count, and in a form (JSON) neither do spaces and the order of the fields. */
  boolean same(Type type, String one, String other) {
    if (type == Type.FORM) {
      try {
        return json.readTree(one).equals(json.readTree(other));
      } catch (IOException e) {
        return false;
      }
    }
    return one.replace("\r", "").strip().equals(other.replace("\r", "").strip());
  }

  private String content(Type type, long key) {
    return contents.computeIfAbsent(key, k -> switch (type) {
      case PROCESS -> camunda.newProcessDefinitionGetXmlRequest(k).send().join();
      case DECISION -> camunda.newDecisionRequirementsGetXmlRequest(k).send().join();
      case FORM -> schema(Optional.ofNullable(forms.get(k)).orElseThrow());
    });
  }

  /** The forms the newest processes name, with the versions the latest tasks of those steps used. */
  private List<Deployed> forms(List<Deployed> processes) {
    Map<String, Set<String>> steps = new TreeMap<>();
    for (Deployed p : processes) {
      if (p.type() == Type.PROCESS && p.uses().stream().anyMatch(u -> u.type() == Type.FORM)) {
        formSteps(content(Type.PROCESS, p.versions().get(0).key()))
            .forEach((form, ids) -> steps.computeIfAbsent(form, k -> new TreeSet<>()).addAll(ids));
      }
    }
    Map<String, Map<Long, Version>> found = new HashMap<>();
    Set<Long> seen = new HashSet<>();
    for (String step : new TreeSet<>(steps.values().stream().flatMap(Set::stream).toList())) {
      for (UserTask task : camunda.newUserTaskSearchRequest().filter(f -> f.elementId(step))
          .sort(s -> s.creationDate().desc()).page(p -> p.limit(100)).send().join().items()) {
        Long key = task.getFormKey();
        if (key == null || !seen.add(key)) {
          continue;
        }
        try {
          Form f = forms.computeIfAbsent(key, k -> camunda.newUserTaskGetFormRequest(task.getUserTaskKey()).send().join());
          found.computeIfAbsent(f.getFormId(), k -> new HashMap<>())
              .put(key, new Version((int) f.getVersion(), key, null, null, "ACTIVE"));
        } catch (RuntimeException e) {
          LOG.warn("Could not read the form of task {}: {}", task.getUserTaskKey(), e.getMessage());
        }
      }
    }
    Set<String> ids = new TreeSet<>(steps.keySet());
    ids.addAll(found.keySet());
    List<Deployed> result = new ArrayList<>();
    for (String id : ids) {
      List<Version> versions = found.getOrDefault(id, Map.of()).values().stream()
          .sorted(Comparator.comparingInt(Version::version).reversed()).toList();
      String appFile = appFiles.stream().filter(f -> f.type() == Type.FORM && f.id().equals(id)).map(AppFile::name)
          .findFirst().orElse(null);
      result.add(versions.isEmpty()
          ? new Deployed(Type.FORM, id, id, versions, List.of(), List.of(), List.of(), appFile,
              appFile == null ? Match.NOT_IN_APP : Match.UNKNOWN, null)
          : describe(Type.FORM, id, id, versions));
    }
    return result;
  }

  static List<Deployed> usedBy(List<Deployed> all) {
    return all.stream().map(r -> new Deployed(r.type(), r.id(), r.name(), r.versions(), r.decisions(), r.uses(),
        all.stream().filter(p -> p.uses().stream().anyMatch(u -> u.type() == r.type()
            && (u.id().equals(r.id()) || r.decisions().contains(u.id())))).map(Deployed::id).toList(),
        r.appFile(), r.match(), r.appVersion())).toList();
  }

  /** Processes, decisions and forms a process names; an expression (=...) is only known when it runs. */
  static List<Ref> uses(String bpmn) {
    Document doc = DecisionInsights.parse(bpmn);
    Set<Ref> uses = new java.util.LinkedHashSet<>();
    attributes(doc, "calledElement", "processId").forEach(id -> uses.add(new Ref(Type.PROCESS, id)));
    attributes(doc, "calledDecision", "decisionId").forEach(id -> uses.add(new Ref(Type.DECISION, id)));
    attributes(doc, "formDefinition", "formId").forEach(id -> uses.add(new Ref(Type.FORM, id)));
    return List.copyOf(uses);
  }

  /** Form id -> the steps that show it. */
  static Map<String, List<String>> formSteps(String bpmn) {
    Map<String, List<String>> steps = new TreeMap<>();
    NodeList definitions = DecisionInsights.parse(bpmn).getElementsByTagNameNS("*", "formDefinition");
    for (int i = 0; i < definitions.getLength(); i++) {
      Element definition = (Element) definitions.item(i);
      if (!definition.getAttribute("formId").isBlank()
          && definition.getParentNode().getParentNode() instanceof Element step) { // step > extensionElements > this
        steps.computeIfAbsent(definition.getAttribute("formId"), k -> new ArrayList<>()).add(step.getAttribute("id"));
      }
    }
    return steps;
  }

  static List<String> ids(String xml, String element) {
    return attributes(DecisionInsights.parse(xml), element, "id");
  }

  private static List<String> attributes(Document doc, String element, String attribute) {
    List<String> values = new ArrayList<>();
    NodeList nodes = doc.getElementsByTagNameNS("*", element);
    for (int i = 0; i < nodes.getLength(); i++) {
      String value = ((Element) nodes.item(i)).getAttribute(attribute);
      if (!value.isBlank() && !values.contains(value)) {
        values.add(value);
      }
    }
    return values;
  }

  /** The files in src/main/resources/camunda, which the app deploys when it starts. */
  static List<AppFile> appFiles(ObjectMapper json) {
    List<AppFile> files = new ArrayList<>();
    try {
      for (Type type : Type.values()) {
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:/camunda/*." + type.extension)) {
          String content = r.getContentAsString(StandardCharsets.UTF_8);
          List<String> ids = switch (type) {
            case PROCESS -> ids(content, "process");
            case DECISION -> List.of(DecisionInsights.parse(content).getDocumentElement().getAttribute("id"));
            case FORM -> List.of(json.readTree(content).path("id").asText());
          };
          ids.forEach(id -> files.add(new AppFile(type, id, r.getFilename(), content)));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return List.copyOf(files);
  }

  private String schema(Form form) {
    Object schema = form.getSchema();
    try {
      return schema instanceof String text ? text : json.writeValueAsString(schema);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private String pretty(String text) {
    try {
      JsonNode tree = json.readTree(text);
      return json.writerWithDefaultPrettyPrinter().writeValueAsString(tree);
    } catch (IOException e) {
      return text;
    }
  }

  private static boolean more(Long total, int read) {
    return total != null && total > read;
  }

  private static String state(ProcessDefinitionState state) {
    return state == null ? "ACTIVE" : state.name();
  }
}
