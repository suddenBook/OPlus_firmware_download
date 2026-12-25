package com.desmond.ofd.firmware

import com.desmond.ofd.http.RequestTrouble
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkProblemTest {

    @Test fun only_trouble_that_can_pass_is_worth_another_check() {
        val passing = listOf(
            LinkProblem.Request(RequestTrouble.Timeout),
            LinkProblem.Request(RequestTrouble.Http(503)),
            LinkProblem.GateError("500"),
            LinkProblem.GateError("599"),
        )
        val lasting = listOf(
            LinkProblem.Request(RequestTrouble.Http(403)),
            LinkProblem.GateError("1234"),
            LinkProblem.AntiLeech("2306"),
            LinkProblem.PackageGone,
            LinkProblem.WrongSize(observed = 49, expected = null),
            LinkProblem.ChecksumMismatch,
            LinkProblem.Malformed("not an http or https address"),
        )
        for (problem in passing + lasting) assertEquals("$problem", problem in passing, problem.isTransient)
    }
}
