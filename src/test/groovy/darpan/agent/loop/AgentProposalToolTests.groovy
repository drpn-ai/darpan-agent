package darpan.agent.loop

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-159. One flat, strict tool per proposal kind; the executor turns its input into the {kind, target, after,
 * reasonText, evidence} that create#AuditChangeProposal checks (AgentProvenance.validateShape), so the core is unchanged.
 * Every field of a proposal tool is required; an empty string or list means "not given" and is left out of target and
 * after, so the core reads exactly what it read when the field was absent.
 */
class AgentProposalToolTests {
    static final List<Map> EVIDENCE = [[field: "recordKey", value: "CM-1", source: "HUMAN"]]

    static Map proposal(String tool, Map input) {
        return AgentToolExecutor.proposalParams((Map) AgentToolExecutor.TOOLS[tool].proposal, input)
    }

    @Test
    void "an exclusion with an empty field expression excludes by the primary id"() {
        Map p = proposal("propose_exclusion", [savedRunId: "R1", fileSide: "FILE_1", fieldExpression: "", filterValues: ["CM-1"],
                                               reasonText: "A test memo.", evidence: EVIDENCE])
        assertEquals([kind: "EXCLUSION_FILTER", target: [savedRunId: "R1", fileSide: "FILE_1"], after: [filterValues: ["CM-1"]],
                      reasonText: "A test memo.", evidence: EVIDENCE], p)
        assertEquals('$.records[*].tranId', proposal("propose_exclusion", [savedRunId: "R1", fileSide: "FILE_1",
                fieldExpression: '$.records[*].tranId', filterValues: ["CM-1"], reasonText: "x", evidence: []]).after.fieldExpression)
    }

    @Test
    void "a narrowing keeps only its non-empty lists, and names no causes (DAR-BE-196)"() {
        Map p = proposal("propose_statement_narrowing", [auditId: "A1", checkCode: "C1", statementCode: "R1", diffTypes: [],
                                                         ruleIds: ["RULE_7"], reasonText: "x", evidence: []])
        assertEquals("STATEMENT_NARROWING", p.kind)
        assertEquals([auditId: "A1", checkCode: "C1", statementCode: "R1"], p.target)
        assertEquals([ruleIds: ["RULE_7"]], p.after)
        Map schema = (Map) ((Map) AgentToolExecutor.TOOLS["propose_statement_narrowing"]).get("input_schema")
        assertTrue(((Map) schema.get("properties")).containsKey("ruleIds"), "the schema is the one read")
        assertFalse(((Map) schema.get("properties")).containsKey("conclusionCodes"))
    }

    @Test
    void "expected causes map whole to the check's run"() {
        Map p = proposal("propose_expected_causes", [auditId: "A1", checkCode: "C1", expectedCodes: ["VOIDED"], reasonText: "x", evidence: []])
        assertEquals([kind: "EXPECTED_CAUSES", target: [auditId: "A1", checkCode: "C1"], after: [expectedCodes: ["VOIDED"]],
                      reasonText: "x", evidence: []], p)
    }

    @Test
    void "fix text maps whole"() {
        Map p = proposal("propose_fix_text", [savedRunId: "R1", conclusionCode: "C1", fixActionTemplate: "Re-send it.", reasonText: "x", evidence: []])
        assertEquals([kind: "FIX_TEXT", target: [savedRunId: "R1", conclusionCode: "C1"], after: [fixActionTemplate: "Re-send it."],
                      reasonText: "x", evidence: []], p)
    }

    @Test
    void "conclusion rows drop empty optional fields at every level"() {
        Map p = proposal("propose_conclusion_rows", [savedRunId: "R1", reasonText: "x", evidence: [], rows: [
                [conclusionCode: "VOIDED_MEMO", parentConclusionCode: "", bucket: "", fixActionTemplate: "Close it.",
                 conditions: [[fieldExpression: '$.status', operator: "EQUALS", checkValue: "Voided"],
                              [fieldExpression: '$.note', operator: "IS_EMPTY", checkValue: ""]]],
                [conclusionCode: "OTHER", parentConclusionCode: "VOIDED_MEMO", bucket: "", fixActionTemplate: "", conditions: []]]])
        assertEquals([savedRunId: "R1"], p.target)
        assertEquals([rows: [
                [conclusionCode: "VOIDED_MEMO", fixActionTemplate: "Close it.",
                 conditions: [[fieldExpression: '$.status', operator: "EQUALS", checkValue: "Voided"], [fieldExpression: '$.note', operator: "IS_EMPTY"]]],
                [conclusionCode: "OTHER", parentConclusionCode: "VOIDED_MEMO"]]], p.after)
    }

    @Test
    void "the audit setup tool takes its kind from the input and sends only that kind's fields"() {
        Map settings = proposal("propose_audit_setup", [kind: "AUDIT_SETTINGS", auditId: "A1", time: "06:30", timeZone: "UTC", active: false,
                                                        reasonText: "x", evidence: EVIDENCE])
        assertEquals([kind: "AUDIT_SETTINGS", target: [auditId: "A1"], after: [time: "06:30", timeZone: "UTC", active: false],
                      reasonText: "x", evidence: EVIDENCE], settings)
        Map statement = proposal("propose_audit_setup", [kind: "ADD_STATEMENT", auditId: "A1", text: "Every return is credited.", category: "AUDC_RETURNS",
                                                         weight: "", reasonText: "x", evidence: []])
        assertEquals([kind: "ADD_STATEMENT", target: [auditId: "A1"], after: [text: "Every return is credited.", category: "AUDC_RETURNS"],
                      reasonText: "x", evidence: []], statement)
        Map check = proposal("propose_audit_setup", [kind: "ADD_CHECK", auditId: "A1", label: "Open memos", savedRunId: "R1", statementCode: "S1",
                                                     diffTypes: [], reasonText: "x", evidence: []])
        assertEquals([kind: "ADD_CHECK", target: [auditId: "A1"], after: [label: "Open memos", savedRunId: "R1", statementCode: "S1"],
                      reasonText: "x", evidence: []], check)
        Map tool = AgentToolExecutor.TOOLS["propose_audit_setup"]
        assertEquals("facade.AgentChangeFacadeServices.create#AuditChangeProposal", AgentToolExecutor.route(tool, [kind: "ADD_CHECK", auditId: "A1"]).service)
        Map schema = (Map) tool.get("input_schema")
        assertTrue(AgentToolExecutor.validate(schema, [kind: "AUDIT_SETTINGS", auditId: "A1", time: "06:30", reasonText: "x", evidence: []]).isEmpty())
        assertFalse(AgentToolExecutor.validate(schema, [kind: "EXPECTED_CAUSES", auditId: "A1", reasonText: "x", evidence: []]).isEmpty(), "only the three setup kinds")
    }

    /** DRP-176: a check is drafted with the owner the person named; none named sends none. */
    @Test
    void "an ADD_CHECK carries the owner the person named, and an empty owner is left out"() {
        Map owned = proposal("propose_audit_setup", [kind: "ADD_CHECK", auditId: "A1", label: "Online order totals", savedRunId: "RS_100255",
                                                     statementCode: "R1", diffTypes: [], fixOwner: "Vega", reasonText: "x", evidence: []])
        assertEquals([label: "Online order totals", savedRunId: "RS_100255", statementCode: "R1", fixOwner: "Vega"], owned.after)
        Map unowned = proposal("propose_audit_setup", [kind: "ADD_CHECK", auditId: "A1", label: "Online order totals", savedRunId: "RS_100255",
                                                       statementCode: "R1", diffTypes: [], fixOwner: "", reasonText: "x", evidence: []])
        assertEquals([label: "Online order totals", savedRunId: "RS_100255", statementCode: "R1"], unowned.after)
        Map schema = (Map) AgentToolExecutor.TOOLS["propose_audit_setup"].get("input_schema")
        assertTrue(AgentToolExecutor.validate(schema, [kind: "ADD_CHECK", auditId: "A1", label: "L", savedRunId: "R", statementCode: "S",
                                                       fixOwner: "Vega", reasonText: "x", evidence: []]).isEmpty())
    }

    @Test
    void "the statement edit tool names the statement in the target and sends only what changes, false included"() {
        Map off = proposal("propose_statement_edit", [auditId: "A1", statementCode: "R7", active: false, reasonText: "x", evidence: []])
        assertEquals([kind: "STATEMENT_EDIT", target: [auditId: "A1", statementCode: "R7"], after: [active: false], reasonText: "x", evidence: []], off)
        Map reword = proposal("propose_statement_edit", [auditId: "A1", statementCode: "R2", text: "Refunded returns are received within 5 days.",
                                                         reasonText: "x", evidence: EVIDENCE])
        assertEquals([kind: "STATEMENT_EDIT", target: [auditId: "A1", statementCode: "R2"], after: [text: "Refunded returns are received within 5 days."],
                      reasonText: "x", evidence: EVIDENCE], reword)
        Map schema = (Map) AgentToolExecutor.TOOLS["propose_statement_edit"].get("input_schema")
        assertTrue(AgentToolExecutor.validate(schema, [auditId: "A1", statementCode: "R2", active: true, reasonText: "x", evidence: []]).isEmpty())
        assertFalse(AgentToolExecutor.validate(schema, [auditId: "A1", active: true, reasonText: "x", evidence: []]).isEmpty(), "the statement is required")
    }

    // DAR-BE-349. The statement edit also sets a level (DAR-BE-348's gap) and hints, in the after-shape AgentProvenance
    // checks: priority P0, P1, P2 or KNOWN; hints a list of {id, label, why?, system, path, op, value?, match?}.
    static final Map HINT = [id: "memoPosted", label: "Credit memo is posted", why: "A posted memo closes it", system: "NetSuite",
                             path: "status", op: "IN", value: ["Posted"], match: "any"]

    @Test
    void "the statement edit tool sends a level and hints through to after"() {
        Map p = proposal("propose_statement_edit", [auditId: "A1", statementCode: "R11", priority: "P1",
                                                    hints: [HINT, [id: "fulfilled", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId",
                                                                   op: "NOT_BLANK", why: ""]], reasonText: "x", evidence: EVIDENCE])
        assertEquals([kind: "STATEMENT_EDIT", target: [auditId: "A1", statementCode: "R11"],
                      after: [priority: "P1", hints: [HINT, [id: "fulfilled", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId", op: "NOT_BLANK"]]],
                      reasonText: "x", evidence: EVIDENCE], p, "an empty why is left out, as every empty field is")
        assertEquals(["text", "active", "priority", "hints"], AgentToolExecutor.TOOLS["propose_statement_edit"].proposal.after)
    }

    @Test
    void "the statement edit schema takes a level and well-formed hints and refuses the rest"() {
        Map schema = (Map) AgentToolExecutor.TOOLS["propose_statement_edit"].get("input_schema")
        Map base = [auditId: "A1", statementCode: "R11", reasonText: "x", evidence: []]
        assertTrue(AgentToolExecutor.validate(schema, base + [priority: "KNOWN", hints: [HINT]]).isEmpty())
        assertTrue(AgentToolExecutor.validate(schema, base + [hints: [[id: "h", label: "L", system: "Shopify", path: "tags", op: "GT", value: ["5"]]]]).isEmpty(),
                "a number is sent as text, which the save reads")
        assertFalse(AgentToolExecutor.validate(schema, base + [priority: "URGENT"]).isEmpty(), "a level is P0, P1, P2 or KNOWN")
        assertFalse(AgentToolExecutor.validate(schema, base + [hints: [HINT + [op: "EXPLODE"]]]).isEmpty(), "op is a conclusion operator")
        assertFalse(AgentToolExecutor.validate(schema, base + [hints: [HINT + [system: "Magento"]]]).isEmpty(), "system is one Darpan reads")
        assertFalse(AgentToolExecutor.validate(schema, base + [hints: [HINT + [match: "most"]]]).isEmpty(), "match is any or all")
        assertFalse(AgentToolExecutor.validate(schema, base + [hints: [HINT + [values: ["x"]]]]).isEmpty(), "no field the save does not read")
        assertFalse(AgentToolExecutor.validate(schema, base + [hints: [HINT.findAll { it.key != "path" }]]).isEmpty(), "path is required")
        Map hintSchema = (Map) ((Map) ((Map) schema.get("properties")).hints).items
        assertEquals(["IN", "NOT_IN", "STARTS_WITH_ANY", "NOT_STARTS_WITH_ANY", "GT_ZERO", "GT", "LT", "WITHIN_HOURS", "BLANK", "NOT_BLANK"],
                ((Map) ((Map) hintSchema.get("properties")).op).enum, "the operators ConclusionConditionSupport.OPERATORS judges")
        assertEquals(["id", "label", "why", "system", "path", "op", "value", "match"], ((Map) hintSchema.get("properties")).keySet() as List,
                "the fields AuditHints.FIELDS reads")
    }

    // DAR-BE-349. A tool's clearable keys (propose_statement_edit: priority, hints): sent as null or [] they reach after as
    // null, which clears; absent they stay absent; every other key keeps the drop of empty values.
    static final Map EDIT = [auditId: "A1", statementCode: "R11", reasonText: "x", evidence: []]

    @Test
    void "a level sent as null reaches after as null, which clears it"() {
        Map after = (Map) proposal("propose_statement_edit", EDIT + [priority: null]).after
        assertTrue(after.containsKey("priority"))
        assertNull(after.priority)
        assertEquals([priority: null], after)
    }

    @Test
    void "every hint is cleared by an empty list or null"() {
        assertEquals([hints: null], proposal("propose_statement_edit", EDIT + [hints: []]).after)
        assertEquals([hints: null], proposal("propose_statement_edit", EDIT + [hints: null]).after)
        assertEquals([priority: null, hints: null], proposal("propose_statement_edit", EDIT + [priority: null, hints: []]).after)
    }

    @Test
    void "a clearable key left out stays out, so nothing is cleared"() {
        Map after = (Map) proposal("propose_statement_edit", EDIT + [text: "Every return is refunded."]).after
        assertEquals([text: "Every return is refunded."], after)
        assertFalse(after.containsKey("priority"))
        assertFalse(after.containsKey("hints"))
        assertEquals("", proposal("propose_statement_edit", EDIT + [priority: "", text: "T"]).after.priority ?: "",
                "an empty string is still not given, not a clear")
        assertFalse(((Map) proposal("propose_statement_edit", EDIT + [priority: "", text: "T"]).after).containsKey("priority"))
    }

    @Test
    void "a key that is not clearable is still dropped when null or empty"() {
        assertEquals([priority: "P1"], proposal("propose_statement_edit", EDIT + [priority: "P1", text: null, active: null]).after)
        Map setup = proposal("propose_audit_setup", [kind: "AUDIT_SETTINGS", auditId: "A1", active: null, time: "06:00", reasonText: "x", evidence: []])
        assertEquals([time: "06:00"], setup.after, "another tool has no clearable keys")
    }

    @Test
    void "only a clearable key may be null in the input, and only on its own tool"() {
        Map edit = AgentToolExecutor.TOOLS["propose_statement_edit"]
        assertEquals([], AgentToolExecutor.inputProblems(edit, EDIT + [priority: null, hints: null]))
        assertEquals([], AgentToolExecutor.inputProblems(edit, EDIT + [hints: []]))
        assertEquals(["input.text is null"], AgentToolExecutor.inputProblems(edit, EDIT + [text: null]))
        assertEquals(["input.priority must be one of P0, P1, P2, KNOWN"], AgentToolExecutor.inputProblems(edit, EDIT + [priority: "URGENT"]))
        Map setup = AgentToolExecutor.TOOLS["propose_audit_setup"]
        assertFalse(AgentToolExecutor.inputProblems(setup, [kind: "AUDIT_SETTINGS", auditId: "A1", active: null, reasonText: "x", evidence: []]).isEmpty())
    }

    @Test
    void "every clearable key is one its tool sends in after"() {
        Map<String, List> clearable = AgentToolExecutor.TOOLS.findAll { String name, Map t -> t.proposal?.clearable }
                .collectEntries { String name, Map t -> [(name): t.proposal.clearable] }
        assertEquals([propose_statement_edit: ["priority", "hints"]], clearable)
        clearable.each { String name, List keys ->
            assertTrue(((List) AgentToolExecutor.TOOLS[name].proposal.after).containsAll(keys), name)
        }
    }

    @Test
    void "an empty required value is left out so the core refuses it as missing"() {
        Map p = proposal("propose_exclusion", [savedRunId: "", fileSide: "FILE_1", fieldExpression: "", filterValues: [], reasonText: "x", evidence: []])
        assertFalse(((Map) p.target).containsKey("savedRunId"))
        assertNull(((Map) p.after).filterValues, "no values: create#AuditChangeProposal answers that filterValues is required")
    }

    @Test
    void "get_audit_settings goes to the finding's scope when a finding is open, and to the whole audit when none is"() {
        Map tool = AgentToolExecutor.TOOLS["get_audit_settings"]
        assertEquals([service: "facade.AgentReadFacadeServices.get#AgentAuditScope", params: [findingId: "F-1"]],
                AgentToolExecutor.route(tool, [audit: "month-close", findingId: "F-1"]))
        assertEquals([service: "facade.AuditFacadeServices.get#AuditSettings", params: [audit: "month-close"]],
                AgentToolExecutor.route(tool, [audit: "month-close"]))
        assertEquals([service: "facade.AuditFacadeServices.get#AuditSettings", params: [audit: "month-close"]],
                AgentToolExecutor.route(tool, [audit: "month-close", findingId: " "]))
        assertTrue(AgentToolExecutor.validate((Map) tool.get("input_schema"), [audit: "month-close", findingId: "F-1"]).isEmpty())
    }

    @Test
    void "the knowledge tools pass system and kind through and leave an empty one out (DAR-BE-161)"() {
        Map search = AgentToolExecutor.TOOLS["search_knowledge"]
        assertEquals([service: "facade.AgentReadFacadeServices.search#AgentKnowledge", params: [words: "carrier", system: "shopify", kind: "join-key", limit: 5]],
                AgentToolExecutor.route(search, [words: "carrier", system: "shopify", kind: "join-key", limit: 5]))
        assertEquals([service: "facade.AgentReadFacadeServices.search#AgentKnowledge", params: [words: "carrier"]],
                AgentToolExecutor.route(search, [words: "carrier", system: "", kind: ""]))
        assertTrue(AgentToolExecutor.validate((Map) search.get("input_schema"), [words: "carrier", system: "", kind: ""]).isEmpty())
        assertEquals(["input.system is required", "input.kind is required"],
                AgentToolExecutor.validate((Map) search.get("input_schema"), [words: "carrier"]), "strict: every filter is sent, empty for none")

        Map list = AgentToolExecutor.TOOLS["list_knowledge"]
        assertEquals([service: "facade.AgentReadFacadeServices.list#AgentKnowledge", params: [system: "netsuite"]],
                AgentToolExecutor.route(list, [system: "netsuite", kind: ""]))
        assertEquals([service: "facade.AgentReadFacadeServices.list#AgentKnowledge", params: [:]], AgentToolExecutor.route(list, [system: "", kind: ""]))
        assertFalse(AgentToolExecutor.validate((Map) list.get("input_schema"), [system: "", kind: "", words: "x"]).isEmpty(), "no other field")

        Map read = AgentToolExecutor.TOOLS["read_knowledge"]
        assertEquals([service: "facade.AgentReadFacadeServices.get#AgentKnowledge", params: [key: "hotwax/order-id"]],
                AgentToolExecutor.route(read, [key: "hotwax/order-id"]))
        assertFalse(AgentToolExecutor.validate((Map) read.get("input_schema"), [:]).isEmpty(), "the key is required")
        ["search_knowledge", "list_knowledge", "read_knowledge"].each { assertTrue(AgentToolExecutor.isReadTool(it), it) }
    }

    @Test
    void "a read tool leaves out empty strings and nulls, and keeps a proposal or control tool's input as it routes it"() {
        Map lookalikes = AgentToolExecutor.TOOLS["find_lookalikes"]
        assertEquals([findingId: "F-1"], AgentToolExecutor.route(lookalikes, [findingId: "F-1", limit: null]).params)
        Map settings = AgentToolExecutor.TOOLS["get_audit_settings"]
        assertEquals([service: "facade.AuditFacadeServices.get#AuditSettings", params: [audit: "month-close"]],
                AgentToolExecutor.route(settings, [audit: "month-close", findingId: ""]))
    }

    @Test
    void "investigator holds the knowledge map beside the word search, and no other role holds a knowledge tool"() {
        assertEquals(["get_finding", "find_lookalikes", "search_knowledge", "list_knowledge", "read_knowledge", "get_audit_settings"], RoleSpec.investigator().tools)
        [RoleSpec.author(), RoleSpec.queryAuthor()].each { RoleSpec r ->
            assertTrue(r.tools.every { !it.contains("knowledge") }, r.toString())
        }
    }

    @Test
    void "a list service is a read verb a tool may map to"() {
        Map schema = [type: "object", additionalProperties: false, properties: [:]]
        assertEquals(["t"], AgentToolExecutor.parseCatalog([[name: "t", service: "facade.X.list#Thing", input_schema: schema]]).keySet().toList())
        assertEquals("facade.AgentReadFacadeServices.list#AgentKnowledge", AgentToolExecutor.serviceOf("list_knowledge"))
    }

    @Test
    void "find_lookalikes maps to the compact lookalike read with its limit as the service allows"() {
        Map tool = AgentToolExecutor.TOOLS["find_lookalikes"]
        assertEquals([service: "facade.AgentReadFacadeServices.find#AuditFindingLookalikes", params: [findingId: "F-1", limit: 3]],
                AgentToolExecutor.route(tool, [findingId: "F-1", limit: 3]))
        assertTrue(((String) ((Map) ((Map) tool.get("input_schema")).get("properties")).limit.description).contains("1 to 10"))
    }

    @Test
    void "every proposal tool maps to the one proposal service and is read by the author as a proposal"() {
        List<String> tools = AgentToolExecutor.TOOLS.findAll { k, v -> v.proposal != null }.keySet() as List
        assertEquals(["propose_audit_setup", "propose_conclusion_rows", "propose_exclusion", "propose_expected_causes", "propose_fix_text",
                      "propose_statement_edit", "propose_statement_narrowing"], tools.sort())
        tools.each { String t ->
            assertEquals("facade.AgentChangeFacadeServices.create#AuditChangeProposal", AgentToolExecutor.serviceOf(t), t)
            assertTrue(AgentToolExecutor.isProposalTool(t), t)
        }
        assertFalse(AgentToolExecutor.isProposalTool("raise_ticket"))
    }
}
