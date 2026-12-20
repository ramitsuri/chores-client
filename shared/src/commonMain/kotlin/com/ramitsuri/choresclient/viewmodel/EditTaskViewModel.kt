package com.ramitsuri.choresclient.viewmodel

import com.ramitsuri.choresclient.data.settings.PrefManager
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.entities.Task
import com.ramitsuri.choresclient.model.enums.ActiveStatus
import com.ramitsuri.choresclient.model.enums.RepeatUnit
import com.ramitsuri.choresclient.model.error.EditTaskError
import com.ramitsuri.choresclient.model.view.EditTaskViewState
import com.ramitsuri.choresclient.model.view.RepeatUnitSelectionItem
import com.ramitsuri.choresclient.repositories.TasksRepository
import com.ramitsuri.choresclient.utils.DispatcherProvider
import com.ramitsuri.choresclient.utils.LogHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toLocalDateTime
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class EditTaskViewModel(
    taskId: String,
    private val tasksRepository: TasksRepository,
    private val prefManager: PrefManager,
    private val dispatchers: DispatcherProvider,
) : ViewModel(), KoinComponent {
    private val logger: LogHelper by inject()

    private var task: Task? = null
    private val _state: MutableStateFlow<EditTaskViewState> = MutableStateFlow(EditTaskViewState())
    val state: StateFlow<EditTaskViewState> = _state

    private val _taskEdited: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val taskEdited: StateFlow<Boolean> = _taskEdited

    init {
        viewModelScope.launch {
            task = tasksRepository.getTask(taskId)
            val task = task
            if (task == null) {
                _state.update {
                    it.copy(loading = false, error = EditTaskError.TaskNotFound)
                }
                return@launch
            }
            _state.update { previousState ->
                previousState.copy(
                    taskName = task.name,
                    taskDescription = task.description,
                    repeatValue = task.repeatValue,
                    repeatUnits = RepeatUnit.entries
                        .map { repeatUnit ->
                            RepeatUnitSelectionItem(
                                repeatUnit,
                                selected = repeatUnit == task.repeatUnit
                            )
                        },
                    date = task.dueDateTime.date,
                    time = task.dueDateTime.time,
                    morningTime = prefManager.getMorningTime(),
                    eveningTime = prefManager.getEveningTime(),
                    rotateMember = task.rotateMember,
                    loading = false,
                    repeatEndDate = task.repeatEndDateTime?.date,
                    now = Clock.System.now(),
                    status = task.status,
                    error = null,
                )
            }
            updateCanEditTask()
        }
    }

    fun editTaskRequested() {
        val value = _state.value
        if (!value.enableEditTask) {
            return
        }

        _state.update {
            it.copy(loading = true)
        }

        val repeatUnit = value.repeatUnits.first { it.getIsSelected() }.toRepeatUnit()

        if (areNewValuesSameAsOriginal(value)) {
            _state.update {
                it.copy(loading = false)
            }
            setTaskEdited()
            return
        }

        val task = task
        if (task == null) {
            _state.update {
                it.copy(loading = false)
            }
            return
        }

        val trimmedName = value.taskName.trim()
        val trimmedDescription = value.taskDescription.trim()

        viewModelScope.launch(dispatchers.main) {
            val result = tasksRepository.editTask(
                taskId = task.id,
                name = trimmedName,
                description = trimmedDescription,
                dueDateTime = LocalDateTime(date = value.date, time = value.time),
                repeatValue = value.repeatValue.toLong(),
                repeatUnit = repeatUnit,
                repeatEndDateTime = value.repeatEndDate?.atTime(LocalTime.parse("23:59:59")),
                rotateMember = value.rotateMember,
                status = value.status,
            )
            when (result) {
                is Result.Success -> {
                    setTaskEdited()
                }

                is Result.Failure -> {
                    logger.v(TAG, "Edit task failed: ${result.error}")
                    _state.update {
                        it.copy(loading = false, error = result.error)
                    }
                }
            }
        }
    }

    fun onTaskNameUpdated(newName: String) {
        _state.update {
            it.copy(taskName = newName)
        }
        updateCanEditTask()
    }

    fun onTaskDescriptionUpdated(newDescription: String) {
        _state.update {
            it.copy(taskDescription = newDescription)
        }
        updateCanEditTask()
    }

    fun onRepeatValueUpdated(newRepeatValue: String) {
        val repeatValue = newRepeatValue.toIntOrNull() ?: 0
        _state.update {
            it.copy(repeatValue = repeatValue)
        }
        updateCanEditTask()
    }

    fun onRepeatUnitSelected(newRepeatUnitKeyString: String) {
        if (newRepeatUnitKeyString == RepeatUnit.NONE.key.toString()) {
            onResetRepeatInfo()
        } else {
            _state.update { state ->
                state.copy(
                    repeatUnits = state.repeatUnits.map { item ->
                        item.duplicate(selected = item.getId() == newRepeatUnitKeyString)
                    })
            }
            updateCanEditTask()
        }
    }

    fun onRotateMemberUpdated() {
        _state.update {
            it.copy(rotateMember = !it.rotateMember)
        }
    }

    fun onRepeatEndDatePicked(dateMillis: Long) {
        _state.update {
            it.copy(
                repeatEndDate = Instant
                    .fromEpochMilliseconds(dateMillis)
                    .toLocalDateTime(TimeZone.UTC)
                    .date
            )
        }
    }

    fun onResetRepeatInfo() {
        val task = task ?: return
        _state.update {
            it.copy(
                repeatValue = task.repeatValue,
                repeatUnits = RepeatUnit.entries
                    .map { repeatUnit ->
                        RepeatUnitSelectionItem(
                            repeatUnit = repeatUnit,
                            selected = repeatUnit == task.repeatUnit
                        )
                    },
                repeatEndDate = task.repeatEndDateTime?.date,
                rotateMember = task.rotateMember,
            )
        }
        updateCanEditTask()
    }

    fun onDatePicked(dateMillis: Long) {
        _state.update {
            it.copy(
                date = Instant
                    .fromEpochMilliseconds(dateMillis)
                    .toLocalDateTime(TimeZone.UTC)
                    .date
            )
        }
    }

    fun onTimePicked(hour: Int, minute: Int) {
        _state.update {
            it.copy(time = LocalTime(hour = hour, minute = minute))
        }
    }

    fun onActiveStatusSelected(status: ActiveStatus) {
        _state.update {
            it.copy(status = status)
        }
    }

    fun onResetActiveStatus() {
        val task = task ?: return
        _state.update {
            it.copy(status = task.status)
        }
    }

    private fun setTaskEdited() {
        _taskEdited.update {
            true
        }
    }

    private fun updateCanEditTask() {
        val value = _state.value
        val repeatUnit = value.repeatUnits.firstOrNull { it.getIsSelected() }?.toRepeatUnit() ?: RepeatUnit.NONE

        val isRepeatingUnit = repeatUnit in setOf(
            RepeatUnit.HOUR,
            RepeatUnit.DAY,
            RepeatUnit.WEEK,
            RepeatUnit.MONTH,
            RepeatUnit.YEAR
        )
        val isRepeatValueValid = !isRepeatingUnit || value.repeatValue >= 1

        val canEdit = value.taskName.isNotBlank() &&
                value.taskName.length <= 50 &&
                value.taskDescription.length <= 250 &&
                isRepeatValueValid

        _state.update {
            it.copy(enableEditTask = canEdit)
        }
    }

    private fun areNewValuesSameAsOriginal(value: EditTaskViewState): Boolean {
        return task?.name == value.taskName &&
                task?.description == value.taskDescription &&
                task?.repeatValue == value.repeatValue &&
                task?.repeatUnit == value.repeatUnits.first { it.getIsSelected() }.toRepeatUnit() &&
                task?.repeatEndDateTime?.date == value.repeatEndDate &&
                task?.dueDateTime?.date == value.date &&
                task?.dueDateTime?.time == value.time &&
                task?.rotateMember == value.rotateMember &&
                task?.status == value.status
    }

    companion object {
        private const val TAG = "EditTaskViewModel"
    }
}
