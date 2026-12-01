package com.meassistpro.app

import org.junit.Test
import org.junit.Assert.*
import java.time.Instant

class LocalDispatchRulesTest {
    @Test fun validatesAssignment(){
        LocalDispatchRules.validateAssignment("OPEN","AVAILABLE",false,listOf("Testing")," testing ",15)
        assertTrue(LocalDispatchRules.isActive("ASSIGNED"))
        assertFalse(LocalDispatchRules.isActive("RESOLVED"))
    }
    @Test fun rejectsBusyWrongSkillAndInvalidTarget(){
        for(args in listOf(
            Triple("AVAILABLE",true,listOf("Testing")),
            Triple("BREAK",false,listOf("Testing")),
            Triple("AVAILABLE",false,listOf("Network"))
        )){
            assertThrows(IllegalArgumentException::class.java){
                LocalDispatchRules.validateAssignment("OPEN",args.first,args.second,args.third,"Testing",15)
            }
        }
        assertThrows(IllegalArgumentException::class.java){LocalDispatchRules.validateAssignment("CLOSED","AVAILABLE",false,listOf("Testing"),"Testing",15)}
        assertThrows(IllegalArgumentException::class.java){LocalDispatchRules.validateAssignment("OPEN","AVAILABLE",false,listOf("Testing"),"Testing",0)}
    }
    @Test fun repairEstimate(){
        val now=Instant.parse("2026-01-01T10:10:30Z")
        assertEquals(15,LocalDispatchRules.remainingMinutes(15,"",now))
        assertEquals(5,LocalDispatchRules.remainingMinutes(15,"2026-01-01T10:00:00Z",now))
        assertEquals(0,LocalDispatchRules.remainingMinutes(5,"2026-01-01T10:00:00Z",now))
    }
}
