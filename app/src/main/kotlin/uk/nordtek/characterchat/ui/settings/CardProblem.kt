package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.card.CardError
import uk.nordtek.characterchat.card.CardException

/** Fixed failure categories of card export / import as the screens show them (never an exception text). */
enum class CardProblem { NOT_A_CARD, UNSUPPORTED_VERSION, TOO_LARGE, NO_SPACE, IO, SNAPSHOT_FAILED }

internal fun CardError.toProblem(): CardProblem = when (this) {
    CardError.NOT_A_CARD -> CardProblem.NOT_A_CARD
    CardError.UNSUPPORTED_VERSION -> CardProblem.UNSUPPORTED_VERSION
    CardError.TOO_LARGE -> CardProblem.TOO_LARGE
    CardError.NO_SPACE -> CardProblem.NO_SPACE
    CardError.IO -> CardProblem.IO
    CardError.SNAPSHOT_FAILED -> CardProblem.SNAPSHOT_FAILED
}

/** Anything that is not a [CardException] is shown as a plain I/O problem. */
internal fun Throwable.toCardProblem(): CardProblem = (this as? CardException)?.error?.toProblem() ?: CardProblem.IO

@Composable
internal fun cardProblemText(p: CardProblem): String = stringResource(
    when (p) {
        CardProblem.NOT_A_CARD -> R.string.card_err_not_a_card
        CardProblem.UNSUPPORTED_VERSION -> R.string.card_err_unsupported
        CardProblem.TOO_LARGE -> R.string.card_err_too_large
        CardProblem.NO_SPACE -> R.string.card_err_no_space
        CardProblem.IO -> R.string.card_err_io
        CardProblem.SNAPSHOT_FAILED -> R.string.card_err_snapshot
    },
)
