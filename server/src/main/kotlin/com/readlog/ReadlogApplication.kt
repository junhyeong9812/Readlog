package com.readlog

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class ReadlogApplication

fun main(args: Array<String>) {
    runApplication<ReadlogApplication>(*args)
}
