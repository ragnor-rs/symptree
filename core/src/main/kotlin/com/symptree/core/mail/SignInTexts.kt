package com.symptree.core.mail

/**
 * The words of the sign-in email and of the page its link opens (issue #35).
 * These are `core`'s own: nothing of the app's catalogue, since the email and
 * the page are reached outside the app. `{clinic}` and `{link}` are filled in.
 */
data class SignInTexts(
    val mailSubject: String,
    val mailBody: String,
    val pageTitle: String,
    val pageConfirm: String,
    val pageButton: String,
    val pageDone: String,
    val pageExpired: String,
) {
    companion object {
        private val RU = SignInTexts(
            mailSubject = "Вход в приложение клиники «{clinic}»",
            mailBody = "Чтобы войти в приложение клиники «{clinic}», откройте ссылку и нажмите «Войти»:\n\n{link}\n\n" +
                "Ссылка действует 10 минут. Если вы не входили, просто проигнорируйте это письмо.",
            pageTitle = "Вход",
            pageConfirm = "Войти в приложение клиники «{clinic}»?",
            pageButton = "Войти",
            pageDone = "Готово. Вернитесь в приложение.",
            pageExpired = "Ссылка недействительна или устарела. Начните вход в приложении заново.",
        )
        private val KK = SignInTexts(
            mailSubject = "«{clinic}» клиникасының қосымшасына кіру",
            mailBody = "«{clinic}» клиникасының қосымшасына кіру үшін сілтемені ашып, «Кіру» түймесін басыңыз:\n\n" +
                "{link}\n\nСілтеме 10 минут жарамды. Егер сіз кірмесеңіз, бұл хатты елемеңіз.",
            pageTitle = "Кіру",
            pageConfirm = "«{clinic}» клиникасының қосымшасына кіресіз бе?",
            pageButton = "Кіру",
            pageDone = "Дайын. Қосымшаға оралыңыз.",
            pageExpired = "Сілтеме жарамсыз немесе мерзімі өтті. Қосымшада кіруді қайта бастаңыз.",
        )
        private val EN = SignInTexts(
            mailSubject = "Sign in to the {clinic} app",
            mailBody = "To sign in to the {clinic} app, open this link and press \"Sign in\":\n\n{link}\n\n" +
                "The link works for 10 minutes. If you did not try to sign in, ignore this email.",
            pageTitle = "Sign in",
            pageConfirm = "Sign in to the {clinic} app?",
            pageButton = "Sign in",
            pageDone = "Done. Go back to the app.",
            pageExpired = "This link is invalid or has expired. Start signing in again in the app.",
        )

        /** The texts in [language], or in Russian where `core` has none in it. */
        fun forLanguage(language: String): SignInTexts = when (language) {
            "kk" -> KK
            "en" -> EN
            else -> RU
        }
    }
}
