package sweka.web

import sweka.shared.UserBrief

// sbirds-lib の画面の部品（.st からは sweka.web.* として見える）
export sbirds.web.{ApiError, AppNames, Backdrop, Dialog, Dom, Fallback, LeaveGuard, Observe, Opt, Person, Pwa, Toasts}

/** メンバーに加える人を名前で探す（UserPicker に渡す）. */
object UserSearch extends sbirds.web.PeopleSearch[UserBrief](Api.users(_), Fmt.person)
