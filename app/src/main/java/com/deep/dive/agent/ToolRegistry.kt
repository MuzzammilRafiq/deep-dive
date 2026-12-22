package com.deep.dive.agent

/**
 * The agent's tool modules, in the order their tools appear in the model's tool list. That list is part of the
 * prompt and its cache (pinned by ToolSpecsPinTest), so reordering it costs every user a cold cache: add a new
 * module at the end. A module that needs the phone itself takes
 * [ToolDeps.context], which is null in unit tests, e.g. `d.context?.let { DeviceInfoModule(BatteryProvider.of(it)) }`.
 */
internal object ToolRegistry {
    fun modules(d: ToolDeps): List<ToolModule> {
        val phone = PhoneModule(
            d.phone, d.device, d.confirming,
            asks = d.gate, userAskedCall = d.userAskedCall, userAskedAlarm = d.userAskedAlarm, userAskedTimer = d.userAskedTimer,
        )
        return listOfNotNull(
            d.screen,
            FileModule(d.files, d.confirming),
            UserModule(d.gate),
            MemoryModule(d.memory, d.gate) { d.historyTainted || d.runTainted() },
            phone,
            ReplyModule(),
            MessagingModule(d.messaging, d.gate, d.userFixedSend, d.userAskedDelete),
            PlanModule(),
            ControlsModule(d.phone?.controls),
            PeopleModule(d.phone?.callLog, d.phone?.contactAdder, d.gate, d.userGaveContact),
            StepNoteModule(),
        )
    }
}
