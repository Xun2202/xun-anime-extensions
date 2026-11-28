package eu.kanade.tachiyomi.animeextension.all.idolcomplexxun

import aniyomi.lib.sankakumedia.SankakuMediaSource

class IdolComplexXun :
    SankakuMediaSource(
        name = "Idol Complex Xun",
        baseUrl = "https://www.idolcomplex.com",
        apiUrl = "https://i.sankakuapi.com",
        loginUrl = "https://login.idol.sankakucomplex.com",
        loginClientId = "idol-web-app",
    )
