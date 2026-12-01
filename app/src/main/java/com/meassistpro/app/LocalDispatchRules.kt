package com.meassistpro.app

import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.ceil

internal object LocalDispatchRules {
    fun isActive(status:String)=status in listOf("ASSIGNED","IN_PROGRESS")
    fun validateAssignment(status:String,availability:String,busy:Boolean,skills:List<String>,category:String,eta:Int){
        require(status=="OPEN"){"Ticket already assigned or closed"}
        require(availability=="AVAILABLE" && !busy){"Engineer is not available"}
        require(skills.any{it.trim().lowercase(Locale.ROOT)==category.trim().lowercase(Locale.ROOT)}){"Engineer skill does not match issue category"}
        require(eta in 1..10080){"Enter a repair target between 1 and 10080 minutes"}
    }
    fun remainingMinutes(target:Int,started:String,now:Instant):Int{
        if(started.isBlank())return target
        val elapsed=Duration.between(Instant.parse(started),now).seconds.coerceAtLeast(0)
        return ceil((target*60L-elapsed).coerceAtLeast(0)/60.0).toInt()
    }
}
