package ants

import org.operaton.bpm.model.bpmn.Bpmn
import org.operaton.bpm.model.bpmn.impl.BpmnModelConstants.BPMN20_NS
import org.operaton.bpm.model.bpmn.BpmnModelInstance
import org.operaton.bpm.model.bpmn.instance.BaseElement
import org.operaton.bpm.model.bpmn.instance.BoundaryEvent
import org.operaton.bpm.model.bpmn.instance.CallActivity
import org.operaton.bpm.model.bpmn.instance.EventDefinition
import org.operaton.bpm.model.bpmn.instance.ExclusiveGateway
import org.operaton.bpm.model.bpmn.instance.IntermediateCatchEvent
import org.operaton.bpm.model.bpmn.instance.MultiInstanceLoopCharacteristics
import org.operaton.bpm.model.bpmn.instance.Participant
import org.operaton.bpm.model.bpmn.instance.Process
import org.operaton.bpm.model.bpmn.instance.SequenceFlow
import org.operaton.bpm.model.bpmn.instance.ServiceTask
import org.operaton.bpm.model.bpmn.instance.StartEvent
import org.operaton.bpm.model.bpmn.instance.SubProcess
import org.operaton.bpm.model.bpmn.instance.TimerEventDefinition
import org.operaton.bpm.model.bpmn.instance.UserTask
import org.operaton.bpm.model.bpmn.instance.operaton.OperatonFormData
import org.operaton.bpm.model.bpmn.instance.operaton.OperatonFormField
import org.operaton.bpm.model.bpmn.instance.operaton.OperatonInputOutput
import org.operaton.bpm.model.xml.ModelException
import org.operaton.bpm.model.xml.instance.DomElement
import org.operaton.bpm.model.xml.instance.ModelElementInstance
import org.springframework.stereotype.Component
import org.operaton.bpm.engine.RepositoryService
import tools.jackson.databind.json.JsonMapper

/** One thing wrong with a Process, on the element it names (a BPMN id, or null for the whole file). A warning doesn't stop Publish. */
data class Check(val element: String?, val message: String, val warning: Boolean = false)

/**
 * The Checks: what **Publish** refuses, shown live in the modeler and on import. Each kind of Check reads the
 * Process, written with `operaton:` only, and gives its Checks; a new kind is one more function in [kinds].
 */
@Component
class Checks(private val catalogue: Catalogue, private val scripts: Scripts, private val drafted: DraftedItems, private val repository: RepositoryService) {
    private val kinds: List<(BpmnModelInstance) -> List<Check>> = listOf(::refusedElements, ::refusedUses, ::oneStartEvent, ::startFormNames, ::emptyInputs, ::emptyNotifyLines, ::defaultPaths, ::timerTimes, ::timerStarts, ::reviewSendBacks,
        { agentTasks(catalogue, scripts, drafted, it) }, { references(it, scripts) }, // these two in AgentTaskChecks.kt
        { scriptTasks(scripts, catalogue, drafted, it) },
        { calls(repository, it) }) // in CallActivityChecks.kt

    /** What the input pickers of the Task [element] in [bpmn] offer, as `${…}` references; see [offered]. */
    fun inputs(bpmn: String, element: String) = offered(Bpmn.readModelFromStream(bpmn.byteInputStream()), element, scripts) { key ->
        repository.createProcessDefinitionQuery().processDefinitionKey(key).latestVersion().singleResult()?.let { repository.getBpmnModelInstance(it.id) }
    }

    /** What later Tasks read of each Task's Result in [bpmn], by id; see [laterRead]. */
    fun laterRead(bpmn: String) = laterRead(Bpmn.readModelFromStream(bpmn.byteInputStream()), scripts)

    fun of(bpmn: String): List<Check> = try {
        Bpmn.readModelFromStream(bpmn.byteInputStream()).let { model -> kinds.flatMap { it(model) } }
    } catch (e: ModelException) {
        // The schema's own words are in the cause, such as which element isn't allowed where.
        listOf(Check(null, generateSequence<Throwable>(e) { it.cause }.last().message ?: "The file isn't BPMN."))
    }
}

/** The Built-in Tasks, by the topic Ants carries each out on, with their name and what each does. */
val builtIns = mapOf(
    "clone-repos" to mapOf("name" to "Clone repos", "does" to "clones the named repos into the Run workspace on the work branch."),
    "accept-recommendations" to mapOf("name" to "Accept recommendations", "does" to "answers a Round with every recommendation.",
        "asker" to "The Agent Task whose Round it answers."),
    "push" to mapOf("name" to "Push", "does" to "waits for you to push the work branch of every repo."),
    Notify.TOPIC to mapOf("name" to "Notify", "does" to "tells you something without waiting, such as that a pipeline failed: adds its line as a Notice to the Notification list, and the Run goes on at once.",
        "line" to "The one line the Notice says. ${'$'}{…} names an earlier Result or a start-form field, as in ${Notify.EXAMPLE}."),
)

/** What Ants calls each element the modeler shows, by the modeler's kind, and what it does there: the palette's tooltip and the panel's explanation. */
internal val elementKinds = mapOf(
    "process" to ("Process" to "How one kind of job gets done. Every Run of it starts at its start event with the start form's fields."),
    "start" to ("Start event" to "Where a Run begins; a Process has exactly one. Its fields are the start form you fill in on the Process page, and every Task can read them as \${field}."),
    "end" to ("End event" to "A path ends here, and the Run finishes when every path has. Several end events are fine, named for how the Run ended."),
    "timer" to ("Timer" to "The flow waits here for a while or until a time. No Agent runs and no slot is held. Dropped on the edge of a User Task, it becomes a timer boundary."),
    "timer-boundary" to ("Timer boundary" to "On a User Task only: when it fires, the user's Task is cancelled and the Run takes this path instead, such as Accept recommendations."),
    "exclusive" to ("Decision (exclusive gateway)" to "Take exactly one path, or merge paths back together. Loops are drawn with it."),
    "parallel" to ("Parallel gateway" to "Run branches at the same time, then wait for all of them to join."),
    "agent" to ("Agent Task" to "An Agent runs one of its Skills and hands back a Result, which later Tasks read under this Task's id."),
    "user" to ("User Task" to "The Run waits here, on the Notification list, until you act. Other branches keep going."),
    "built-in" to ("Built-in Task" to "Ants does this itself. No Agent, no tokens, no slot."),
    "script" to ("Script Task" to "Runs one of your Scripts in the Run workspace, its inputs as \${…} parameters. No Agent, no tokens, no slot. Later Tasks read its Result, {exitCode, output, payload}, under this Task's id, and a non-zero exit fails it."),
    "task" to ("Plain Task" to "Ants would pass straight through this, doing nothing. What should it be?"),
    "subprocess" to ("Sub-process" to "Groups part of the flow into one box, such as a question loop, which can run as a multi-instance. Collapse it from the wrench menu to tidy the diagram."),
    "call" to ("Call a Process" to "Runs another Process as one step, inside this Run; its Result is every Task Result of the called Process."),
    "annotation" to ("Text annotation" to "A note for people reading the diagram. Ants ignores it when running."),
    "group" to ("Group" to "A frame around elements that belong together. Ants ignores it when running."),
    "flow" to ("Path" to "The path a Run takes from one element to the next."),
).mapValues { (_, it) -> mapOf("name" to it.first, "explain" to it.second) }

/**
 * What the modeler's User Task panel asks for each kind, in its kind dropdown's order: a field is an input parameter
 * (`input`, so `${…}` works in it) or an extension property naming a Task (`property`).
 */
private val userTaskFields: Map<UserTaskKind, List<Map<String, String>>> = run {
    val sendBack = mapOf("label" to "Send back resumes", "property" to SEND_BACK, "help" to "The Agent Task that Send back resumes with your comment.")
    mapOf(
        UserTaskKind.ANSWER_ROUND to listOf(mapOf("label" to "Asker", "property" to ASKER, "help" to "The Agent Task whose Round of questions you answer. It is resumed with your answers.")),
        UserTaskKind.APPROVE to listOf(
            mapOf("label" to "Title", "input" to "title", "help" to "What you are asked to approve.", "example" to "Ship the release notes?"),
            mapOf("label" to "Show", "input" to "show", "help" to "A file in the Run workspace, or a \${…} such as an earlier Result, shown as markdown.", "example" to "notes.md"),
            sendBack,
        ),
        UserTaskKind.REVIEW_CHANGES to listOf(
            mapOf("label" to "Walkthrough", "property" to WALKTHROUGH, "help" to "The Task whose Story set the Story tab shows. Without it, By repo only."),
            sendBack,
        ),
    )
}

/**
 * The kinds the palette and the Process Builder's `add_element` draw, in order: the BPMN type of each, its attributes, and
 * what bpmn-js' element factory needs beyond them.
 */
val drawnKinds: Map<String, Map<String, Any>> = linkedMapOf(
    "start" to mapOf("type" to "bpmn:StartEvent"),
    "end" to mapOf("type" to "bpmn:EndEvent"),
    "timer" to mapOf("type" to "bpmn:IntermediateCatchEvent", "eventDefinitionType" to "bpmn:TimerEventDefinition"),
    "exclusive" to mapOf("type" to "bpmn:ExclusiveGateway"),
    "parallel" to mapOf("type" to "bpmn:ParallelGateway"),
    "agent" to mapOf("type" to "bpmn:ServiceTask", "attrs" to mapOf("camunda:type" to "external", "camunda:topic" to AgentLauncher.TOPIC)),
    "user" to mapOf("type" to "bpmn:UserTask", "attrs" to emptyMap<String, String>()),
    "built-in" to mapOf("type" to "bpmn:ServiceTask", "attrs" to mapOf("camunda:type" to "external", "camunda:topic" to builtIns.keys.first())),
    "script" to mapOf("type" to "bpmn:ServiceTask", "attrs" to mapOf("camunda:type" to "external", "camunda:topic" to ScriptTask.TOPIC)),
    "call" to mapOf("type" to "bpmn:CallActivity"),
    "subprocess" to mapOf("type" to "bpmn:SubProcess", "isExpanded" to true),
    "annotation" to mapOf("type" to "bpmn:TextAnnotation"),
    "group" to mapOf("type" to "bpmn:Group"),
)

/** How a multi-instance runs its instances: side by side, one after another, or not at all (it runs once). */
val multiInstanceModes = listOf("parallel", "sequential", "none")

/**
 * What the modeler page knows of Ants from the server, as JSON on its canvas's `data-facts`: each element kind's name and
 * explanation, the Built-in Tasks, the start-form field types, Items are Tickets' property and what it does, and the Process's Profile property, what it
 * does and how its empty choice reads, Ants' own Run variables, each User Task kind's fields and Result, and the
 * panel's own wording: how to draw a Process, why an element Ants doesn't run is refused, and what New Skill's Use did.
 */
val modelerFacts: String = JsonMapper.shared().writeValueAsString(mapOf(
    "kinds" to elementKinds,
    "drawn" to drawnKinds,
    "multiInstanceModes" to multiInstanceModes,
    "builtIns" to builtIns,
    "fieldTypes" to FieldType.entries.associate { it.name.lowercase() to it.name.lowercase().replaceFirstChar(Char::uppercase) },
    "itemsAreTickets" to mapOf(
        "property" to ITEMS_ARE_TICKETS,
        "help" to "Each item names a Ticket ($TICKETS/01-hello.md, or 01). An instance waits until its Ticket's Blocked by are " +
            "${Tracked.IN_REVIEW} or ${Tracked.DONE}, a ${Tracked.READY_FOR_HUMAN} Ticket waits for you once its Blocked by have, and a landed instance's Ticket goes ${Tracked.IN_REVIEW}.",
    ),
    "notifyLine" to mapOf("property" to Notify.LINE, "example" to Notify.EXAMPLE),
    "profile" to mapOf(
        "property" to PROFILE,
        "help" to "The Vault and Source map its Runs use, unless the start form picks another Profile.",
        "none" to "The default",
    ),
    "level" to mapOf(
        "property" to LEVEL,
        "ladders" to Level.LADDERS.mapValues { (_, ladder) ->
            mapOf(
                "levels" to ladder.range.map { mapOf("value" to it.toString(), "label" to ladder.option(it)) },
                "help" to "The model and effort it runs on, ${ladder.range.first} to ${ladder.range.last}, before its Agent's.",
            )
        },
        "none" to "The Agent's level",
    ),
    "runVariables" to RUN_VARIABLES,
    "userTasks" to userTaskFields.map { (kind, fields) -> mapOf("value" to kind.value.orEmpty(), "key" to kind.key, "name" to kind.title, "result" to kind.result, "fields" to fields) },
    "wording" to mapOf(
        "drawing" to "<b>Drawing a Process</b><ol>" +
            "<li>A Run begins at the <b>start event</b> (its start form) and finishes at an <b>end event</b>.</li>" +
            "<li>Add work from the bottom of the palette, or click a shape and pick the next step from its menu: <b>Agent</b>, <b>User</b> or <b>Built-in Task</b>.</li>" +
            "<li>Choose between paths with a <b>decision</b> (◇ ×). Loop by drawing a path back to an earlier Task.</li>" +
            "<li>Run branches side by side with two <b>parallel gateways</b> (◇ +): one splits, one joins.</li>" +
            "<li>Fix everything under <b>Checks</b>, then <b>Publish</b>.</li></ol>",
        "notRun" to "Ants doesn't run this element, so Publish will refuse it.",
        "skillListed" to "Added to {agent}'s Skills in its Draft, and picked on this Task.",
        "skillInYourSkills" to "Added to Your Skills on {agent} in their Draft, and picked on this Task.",
    ),
))

/** The BPMN elements Ants runs, by their XML name; [refusedUses] refuses some uses of them. Anything else is refused. */
private val allowed = setOf(
    "startEvent", "endEvent", "intermediateCatchEvent", "boundaryEvent", "timerEventDefinition", "timeDate", "timeCycle", "timeDuration",
    "exclusiveGateway", "parallelGateway", "sequenceFlow", "conditionExpression",
    "serviceTask", "userTask", "subProcess", "callActivity",
    "multiInstanceLoopCharacteristics", "loopCardinality", "completionCondition",
    "textAnnotation", "text", "group", "association",
    "documentation", "extensionElements", "incoming", "outgoing",
    "laneSet", // its lanes are refused
)

private fun label(name: String?, id: String?) = name?.let { "$it ($id)" } ?: id

/** How a Check names an element: its name and id, or its id alone. */
internal val BaseElement.label get() = label(getAttributeValue("name"), id)

/** The element's extension elements of type [T], such as an Agent Task's `operaton:properties`. */
internal inline fun <reified T : ModelElementInstance> BaseElement.extensions(): List<T> =
    extensionElements?.elementsQuery?.filterByType(T::class.java)?.list().orEmpty()

/** A Task's input parameters. */
internal fun BaseElement.inputs() = extensions<OperatonInputOutput>().flatMap { it.operatonInputParameters }

/** A start event's start-form fields. */
internal fun StartEvent.formFields() = extensions<OperatonFormData>().flatMap { it.operatonFormFields }

internal val OperatonFormField.required get() = operatonValidation?.operatonConstraints.orEmpty().any { it.operatonName == "required" }

/** `adHocSubProcess` as "ad hoc sub process". */
private fun words(name: String) = name.replace(Regex("[A-Z]")) { " " + it.value.lowercase() }

private fun article(what: String) = if (what[0] in "aeiou") "an $what" else "a $what"

/** Every BPMN element written inside a Process, plus pools, read from the XML: Operaton's model skips some, such as an ad hoc sub-process. */
private fun BpmnModelInstance.elements(): List<DomElement> {
    fun below(element: DomElement): List<DomElement> = element.childElements.filter { it.namespaceURI == BPMN20_NS }.flatMap { listOf(it) + below(it) }
    return getModelElementsByType(Process::class.java).flatMap { below(it.domElement) } + getModelElementsByType(Participant::class.java).map { it.domElement }
}

/** Each element Ants doesn't run at all, such as a terminate end event, a DMN Task or a pool. */
private fun refusedElements(model: BpmnModelInstance) = model.elements().filter { it.localName !in allowed }.map { element ->
    val name = element.localName
    // An event definition and a loop are written inside the element drawn, so the Check names that one.
    val shown = if (name.endsWith("EventDefinition") || name.endsWith("LoopCharacteristics")) element.parentElement!! else element
    val what = when {
        name.endsWith("EventDefinition") -> "is " + article(words(name.removeSuffix("EventDefinition")) + " " + words(shown.localName)) + ", which Ants doesn't run."
        name == "task" -> "is a plain Task, which Ants doesn't run: make it an Agent, User or Built-in Task."
        name == "businessRuleTask" -> "is a business rule task (DMN), which Ants doesn't run."
        name == "standardLoopCharacteristics" -> "is a standard loop, which Ants doesn't run: draw the loop with an exclusive gateway."
        else -> "is " + article(words(name)) + ", which Ants doesn't run."
    }
    Check(shown.getAttribute("id"), label(shown.getAttribute("name"), shown.getAttribute("id")) + " " + what)
}

/** The elements Ants runs only in some uses, such as a timer boundary, which must interrupt a User Task. */
private fun refusedUses(model: BpmnModelInstance) = model.getModelElementsByType(BaseElement::class.java).mapNotNull { element ->
    val definitions = element.getChildElementsByType(EventDefinition::class.java)
    val loop = element.getChildElementsByType(MultiInstanceLoopCharacteristics::class.java).firstOrNull()
    val what = when {
        element is BoundaryEvent && definitions.isEmpty() -> "is a boundary event without a timer"
        element is BoundaryEvent && !element.cancelActivity() -> "is a non-interrupting timer boundary event"
        element is BoundaryEvent && element.attachedTo !is UserTask -> "is a timer boundary event on something other than a User Task"
        element is IntermediateCatchEvent && definitions.isEmpty() -> "is an intermediate catch event without a timer"
        element is SubProcess && element.domElement.localName == "subProcess" && element.triggeredByEvent() -> "is an event sub-process"
        element is ServiceTask && element.operatonType != "external" -> "is a service task that isn't an Agent, Script or Built-in Task"
        element is ServiceTask && element.operatonTopic != AgentLauncher.TOPIC && element.operatonTopic != ScriptTask.TOPIC && element.operatonTopic !in builtIns ->
            return@mapNotNull Check(element.id, "${element.label} is on topic ${element.operatonTopic}, which no Built-in Task has.")
        loop == null -> null
        loop.completionCondition != null -> "has a multi-instance completion condition"
        element is ServiceTask && element.operatonTopic != AgentLauncher.TOPIC -> "is a multi-instance Built-in Task"
        element is ServiceTask || element is SubProcess || element is CallActivity -> null
        else -> "is a multi-instance " + words(element.domElement.localName)
    }
    what?.let { Check(element.id, "${element.label} $it, which Ants doesn't run.") }
}

/** A Process, and each sub-process, starts at exactly one start event. */
private fun oneStartEvent(model: BpmnModelInstance) = (
    model.getModelElementsByType(Process::class.java) +
        model.getModelElementsByType(SubProcess::class.java).filter { it.domElement.localName == "subProcess" && !it.triggeredByEvent() }
    ).flatMap { scope ->
        val starts = scope.getChildElementsByType(StartEvent::class.java)
        if (starts.isEmpty()) listOf(Check(scope.id, "${scope.label} has no start event."))
        else starts.drop(1).map { Check(it.id, "${it.label} is a second start event; a Process starts at exactly one.") }
    }

/** Each start-form field is a Run variable, so it needs a name of its own. */
private fun startFormNames(model: BpmnModelInstance) = model.getModelElementsByType(StartEvent::class.java).flatMap { start ->
    val fields = start.formFields()
    fields.groupBy { it.operatonId }.filter { (name, same) -> !name.isNullOrBlank() && same.size > 1 }.keys
        .map { Check(start.id, "${start.label} has more than one start-form field named $it.") } +
        fields.filter { it.operatonId.isNullOrBlank() }
            .map { Check(start.id, "${start.label} has a start-form field, ${it.operatonLabel}, without a variable name.") }
}

/** An Agent Task input left empty: allowed, but likely a slip. */
private fun emptyInputs(model: BpmnModelInstance) = model.getModelElementsByType(ServiceTask::class.java)
    .filter { it.operatonTopic == AgentLauncher.TOPIC }
    .flatMap { task ->
        task.inputs()
            .filter { it.textContent.isBlank() && it.domElement.childElements.isEmpty() }
            .map { Check(task.id, "${task.label} has an empty input ${it.operatonName}.", warning = true) }
    }

/** A Notify with no line would add a Notice that says nothing. */
private fun emptyNotifyLines(model: BpmnModelInstance) = model.getModelElementsByType(ServiceTask::class.java)
    .filter { it.operatonTopic == Notify.TOPIC && it.property(Notify.LINE).isNullOrBlank() }
    .map { Check(it.id, "${it.label} has an empty line, so its Notice would say nothing.") }

/** An exclusive gateway that chooses between paths takes its default one when no condition holds; a merge needs none. */
private fun defaultPaths(model: BpmnModelInstance) = model.getModelElementsByType(ExclusiveGateway::class.java)
    // By sourceRef: a file need not list a gateway's `outgoing`.
    .filter { gateway -> gateway.default == null && model.getModelElementsByType(SequenceFlow::class.java).count { it.source == gateway } > 1 }
    .map { Check(it.id, "${it.label} has no default path.") }

/** A timer waits for a duration, until a date or for a cron time, so it needs one of them. */
private fun timerTimes(model: BpmnModelInstance) = model.getModelElementsByType(TimerEventDefinition::class.java)
    .filter { listOfNotNull(it.timeDuration, it.timeDate, it.timeCycle).all { time -> time.textContent.isBlank() } }
    .map { (it.parentElement as BaseElement).let { event -> Check(event.id, "${event.label} is a timer without a time.") } }

private fun timerStarts(model: BpmnModelInstance) = model.getModelElementsByType(Process::class.java)
    .flatMap { it.getChildElementsByType(StartEvent::class.java) }
    .filter { it.getChildElementsByType(TimerEventDefinition::class.java).isNotEmpty() }
    .map { Check(it.id, "A timer start isn't run by Ants: schedule the Process from its page.") }

/** A Review changes' Send back resumes one Agent Task, so it can't name a multi-instance one, or one inside one. */
private fun reviewSendBacks(model: BpmnModelInstance) = model.getModelElementsByType(UserTask::class.java)
    .filter { it.property(USER_TASK) == UserTaskKind.REVIEW_CHANGES.value }
    .mapNotNull { review ->
        val named = review.property(SEND_BACK)?.let { model.getModelElementById<BaseElement>(it) } ?: return@mapNotNull null
        if (loops(named).isEmpty()) null
        else Check(review.id, "${review.label} sends back to ${named.label}, a multi-instance Task: Send back resumes one Agent Task.")
    }
