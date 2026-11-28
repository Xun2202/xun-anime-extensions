package eu.kanade.tachiyomi.animeextension.all.sankakucomplexxun

import aniyomi.lib.sankakumedia.SankakuMediaSource

class SankakuComplexXun :
    SankakuMediaSource(
        name = "Sankaku Complex Xun",
        baseUrl = "https://www.sankakucomplex.com",
        apiUrl = "https://sankakuapi.com",
        loginUrl = "https://login.sankakucomplex.com",
        loginClientId = "sankaku-web-app",
    )
